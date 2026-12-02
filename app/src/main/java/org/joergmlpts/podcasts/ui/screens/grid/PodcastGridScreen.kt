package org.joergmlpts.podcasts.ui.screens.grid

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.ImageLoader
import org.joergmlpts.podcasts.playback.PlayerUiState
import org.joergmlpts.podcasts.ui.components.AddPodcastDialog
import org.joergmlpts.podcasts.ui.components.MiniPlayer
import org.joergmlpts.podcasts.ui.components.PodcastCard
import org.joergmlpts.podcasts.ui.components.TopBarSearchField

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodcastGridScreen(
    viewModel: PodcastGridViewModel,
    artworkLoader: ImageLoader,
    playerState: PlayerUiState,
    onTogglePlayPause: () -> Unit,
    onRewind15s: () -> Unit,
    onForward30s: () -> Unit,
    onSkipAds: () -> Unit,
    onSeekTo: (positionMs: Long) -> Unit,
    onOpenSpeedSheet: () -> Unit,
    onStopPlayback: () -> Unit,
    onPodcastClick: (String) -> Unit,
) {
    val podcasts by viewModel.podcasts.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val downloadedPodcastIds by viewModel.downloadedPodcastIds.collectAsStateWithLifecycle()

    // The search box only stays on the bar while it holds a query or the listener has tapped the
    // search icon to say they are about to type.
    var isSearchEntryOpen by remember { mutableStateOf(false) }
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val addDialogState by viewModel.addDialogState.collectAsStateWithLifecycle()

    val infiniteTransition = rememberInfiniteTransition(label = "refresh_rotation")
    val rotationAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "rotation"
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Podcasts",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                ),
                actions = {
                    // Title filter, left of the refresh button: an icon until there is something
                    // to search for, a box from then on.
                    TopBarSearchField(
                        query = searchQuery,
                        isEntryOpen = isSearchEntryOpen,
                        onOpenEntry = { isSearchEntryOpen = true },
                        onQueryChange = { query -> viewModel.setSearchQuery(query) },
                        onClearQuery = {
                            isSearchEntryOpen = false
                            viewModel.setSearchQuery("")
                        },
                        hint = "Filter show titles",
                    )

                    // Manual Refresh Button with rotating indicator
                    IconButton(
                        onClick = { viewModel.manualRefresh() },
                        enabled = !isRefreshing
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh Feeds",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = if (isRefreshing) Modifier.rotate(rotationAngle) else Modifier
                        )
                    }

                    // Add Feed Button
                    IconButton(onClick = { viewModel.openAddDialog() }) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Add Podcast RSS",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            )
        },
        bottomBar = {
            if (playerState.currentEpisode != null) {
                // Scaffold does not inset its bottomBar slot, so pad it here: keeps the
                // playback controls clear of the system navigation bar (three-button
                // buttons, gesture hint, or nothing on a device without one).
                Box(
                    modifier = Modifier
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(12.dp)
                ) {
                    MiniPlayer(
                        artworkLoader = artworkLoader,
                        playerState = playerState,
                        onTogglePlayPause = onTogglePlayPause,
                        onRewind15s = onRewind15s,
                        onForward30s = onForward30s,
                        onSkipAds = onSkipAds,
                        onSeekTo = onSeekTo,
                        onOpenSpeedSheet = onOpenSpeedSheet,
                        onStopPlayback = onStopPlayback,
                        onClickPlayer = {
                            playerState.currentPodcast?.let { onPodcastClick(it.id) }
                        }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            if (podcasts.isEmpty()) {
                if (isRefreshing) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                } else if (searchQuery.isNotBlank()) {
                    // Subscriptions exist, none of them match: saying "No Podcasts Yet" here would
                    // send the listener to the + button for a problem they can solve by clearing the
                    // box above.
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                            modifier = Modifier.size(64.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "No Podcasts Match",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Nothing you are subscribed to has \"$searchQuery\" in its title. Clear the search box above to see all of them.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Podcasts,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                            modifier = Modifier.size(64.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "No Podcasts Yet",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Tap the + button above to subscribe to any podcast RSS feed.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 150.dp),
                    contentPadding = PaddingValues(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(podcasts, key = { it.id }) { podcast ->
                        val hasDownloads = downloadedPodcastIds.contains(podcast.id) || downloadedPodcastIds.contains(podcast.feedUrl)
                        PodcastCard(
                            podcast = podcast,
                            artworkLoader = artworkLoader,
                            hasDownloadedEpisodes = hasDownloads,
                            onClick = {
                                viewModel.onPodcastClicked(podcast.id)
                                onPodcastClick(podcast.id)
                            }
                        )
                    }
                }
            }

            // Discover & Add Podcast BottomSheet / Dialog
            if (addDialogState.isOpen) {
                AddPodcastDialog(
                    artworkLoader = artworkLoader,
                    searchQuery = addDialogState.searchQuery,
                    isSearching = addDialogState.isSearching,
                    searchResults = addDialogState.searchResults,
                    subscribingFeedUrl = addDialogState.subscribingFeedUrl,
                    errorMessage = addDialogState.error,
                    onQueryChange = { query -> viewModel.onSearchQueryChange(query) },
                    onSearchSubmit = { query -> viewModel.executeSearch(query) },
                    onSubscribe = { url -> viewModel.subscribeToFeed(url) },
                    onDismiss = { viewModel.closeAddDialog() }
                )
            }
        }
    }
}
