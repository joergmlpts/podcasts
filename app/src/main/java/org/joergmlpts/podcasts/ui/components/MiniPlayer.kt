package org.joergmlpts.podcasts.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import org.joergmlpts.podcasts.R
import org.joergmlpts.podcasts.data.ai.AdSkip
import org.joergmlpts.podcasts.data.ai.findAdSkip
import org.joergmlpts.podcasts.data.ai.MUSIC_BIT
import org.joergmlpts.podcasts.data.ai.SecondRange
import org.joergmlpts.podcasts.data.ai.SegmentBitmapBuilder
import org.joergmlpts.podcasts.data.ai.SPEECH_BIT
import org.joergmlpts.podcasts.data.local.EpisodeEntity
import org.joergmlpts.podcasts.data.local.PodcastEntity
import org.joergmlpts.podcasts.playback.PlayerUiState
import org.joergmlpts.podcasts.ui.artworkModel
import org.joergmlpts.podcasts.ui.newArtworkLoader
import org.joergmlpts.podcasts.ui.theme.PodcastsTheme

@Composable
fun MiniPlayer(
    artworkLoader: ImageLoader,
    playerState: PlayerUiState,
    onTogglePlayPause: () -> Unit,
    onRewind15s: () -> Unit,
    onForward30s: () -> Unit,
    onSkipAds: () -> Unit,
    onSeekTo: (positionMs: Long) -> Unit,
    onOpenSpeedSheet: () -> Unit,
    onStopPlayback: () -> Unit,
    onClickPlayer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val episode = playerState.currentEpisode ?: return
    val podcast = playerState.currentPodcast

    val progress = if (playerState.totalDurationMs > 0) {
        (playerState.currentPositionMs.toFloat() / playerState.totalDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClickPlayer() }
    ) {
        Column {
            // Live playback track progress bar
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)
            )

            // Header Strip: NOW PLAYING label + Top-Right Close Button (Isolated from controls)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "NOW PLAYING",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp
                )
                IconButton(
                    onClick = onStopPlayback,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Stop playback",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // Main Controls Row (Cover, Title, Speed, Rewind, Play/Pause, Forward)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Cover Art
                AsyncImage(
                    model = artworkModel(podcast?.imageUrl),
                    contentDescription = episode.title,
                    imageLoader = artworkLoader,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop
                )

                Spacer(modifier = Modifier.width(8.dp))

                // Title & Subtitle
                Column(
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = episode.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = podcast?.title ?: "Playing Episode",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(4.dp))

                // High-Contrast Playback Speed Pill Button
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.clickable { onOpenSpeedSheet() }
                ) {
                    Text(
                        text = "${playerState.playbackSpeed}x",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                    )
                }

                // Rewind 15s Button
                IconButton(
                    onClick = onRewind15s,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.FastRewind,
                        contentDescription = "Rewind 15s",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Play / Pause / Buffering Button
                if (playerState.isBuffering) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .size(36.dp)
                            .padding(6.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    FilledIconButton(
                        onClick = onTogglePlayPause,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (playerState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (playerState.isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // Forward 30s Button
                IconButton(
                    onClick = onForward30s,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.FastForward,
                        contentDescription = "Forward 30s",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // The audio close-up: the five minutes before and after the playhead, sliding sideways
            // as playback advances. A tap seeks - left of the playhead rewinds, right of it forwards.
            // The player's own copy of the segments is used rather than the episode row, because an
            // analysis started at play time keeps publishing a fuller bitmap into it as it works.
            val audioSegments = playerState.audioSegments
            if ((audioSegments != null) && audioSegments.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                AudioSegmentScroller(
                    segments = audioSegments,
                    durationSec = episode.durationSec,
                    positionMs = playerState.currentPositionMs,
                    onSeekTo = onSeekTo,
                    modifier = Modifier.padding(horizontal = 10.dp),
                    covered = playerState.audioCoverage,
                )

                // Skip Ads sits under the strip because it is the strip's actionable half: the colours
                // show where the music is, this jumps over it. It only exists while the player has
                // something to skip, which is the player's decision, not this component's.
                val adSkip = playerState.adSkip
                if (adSkip != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    SkipAdsButton(
                        adSkip = adSkip,
                        // The pill says how much audio the jump clears, which is measured from the
                        // playhead rather than from the break: the window's last music second can be
                        // well ahead of the first one.
                        positionSec = (playerState.currentPositionMs / 1000L).toInt(),
                        // Ending an episode is the stop action the close button already uses, so the
                        // while-playing analysis is stopped along with the audio.
                        onClick = {
                            if (adSkip is AdSkip.EndEpisode) onStopPlayback() else onSkipAds()
                        },
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                }
            }
        }
    }
}

/**
 * The Skip Ads pill: what the button will do is spelled out in its detail line, because the same button
 * means two different things. Over an ad break it names where the listener lands and how much that saves;
 * when the rest of the episode is music it says the episode is being ended, which is not a skip at all.
 */
@Composable
private fun SkipAdsButton(
    adSkip: AdSkip,
    positionSec: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val breakAhead = adSkip as? AdSkip.AdBreakAhead
    val label = stringResource(R.string.skip_ads_label)
    val detail =
        if (breakAhead != null) {
            stringResource(
                R.string.skip_ads_detail,
                formatEpisodeTime(breakAhead.resumeSecond),
                formatEpisodeTime(breakAhead.resumeSecond - positionSec),
            )
        } else {
            stringResource(R.string.skip_ads_ends_episode)
        }
    // The Canvas-free equivalent of the strip's own description: a screen reader gets the action, not
    // the icon's name.
    val description =
        if (breakAhead != null) {
            stringResource(
                R.string.skip_ads_description,
                formatEpisodeTime(breakAhead.resumeSecond),
            )
        } else {
            stringResource(R.string.skip_ads_end_description)
        }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .semantics { contentDescription = description },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.SkipNext,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f),
                )
            }
        }
    }
}

/** How long the synthetic episode behind the previews is: twenty minutes, enough to scroll the strip. */
private const val PREVIEW_EPISODE_SEC = 1200

/**
 * A synthetic bitmap for the previews: speech throughout except a music stretch from [musicStartSec]
 * up to [musicEndSec].
 *
 * The previews run the real [findAdSkip] over this rather than hand-writing an [AdSkip], so what is drawn
 * is what the player would actually offer at that position.
 */
private fun previewSegments(musicStartSec: Int, musicEndSec: Int): ByteArray {
    val builder = SegmentBitmapBuilder(speechIndices = intArrayOf(0), musicIndices = intArrayOf(1))
    for (second in 0 until PREVIEW_EPISODE_SEC) {
        val code = if ((second >= musicStartSec) && (second < musicEndSec)) MUSIC_BIT else SPEECH_BIT
        builder.mark(second, code)
    }
    return builder.build()
}

private val previewPodcast =
    PodcastEntity(
        id = "preview-podcast",
        title = "Preview Podcast",
        author = "Preview Author",
        description = "",
        feedUrl = "",
        imageUrl = "",
    )

@Preview(showBackground = true, widthDp = 360)
@Composable
private fun MiniPlayerAdBreakPreview() {
    PodcastsTheme {
        val segments = previewSegments(musicStartSec = 900, musicEndSec = 960)
        MiniPlayer(
            artworkLoader = LocalContext.current.newArtworkLoader(),
            playerState =
                PlayerUiState(
                    currentEpisode =
                        EpisodeEntity(
                            id = "preview-episode",
                            podcastId = previewPodcast.id,
                            title = "An episode with an ad break",
                            description = "",
                            pubDate = 0L,
                            audioUrl = "",
                            duration = "20:00",
                            durationSec = PREVIEW_EPISODE_SEC.toLong(),
                            isDownloaded = true,
                        ),
                    currentPodcast = previewPodcast,
                    isPlaying = true,
                    currentPositionMs = 700_000L,
                    totalDurationMs = PREVIEW_EPISODE_SEC * 1000L,
                    audioSegments = segments,
                    audioCoverage = listOf(SecondRange(0, SecondRange.TO_END_OF_EPISODE)),
                    adSkip =
                        findAdSkip(
                            segments = segments,
                            positionSec = 700,
                            durationSec = PREVIEW_EPISODE_SEC,
                        ),
                ),
            onTogglePlayPause = {},
            onRewind15s = {},
            onForward30s = {},
            onSkipAds = {},
            onSeekTo = {},
            onOpenSpeedSheet = {},
            onStopPlayback = {},
            onClickPlayer = {},
        )
    }
}

@Preview(showBackground = true, widthDp = 360)
@Composable
private fun MiniPlayerEndEpisodePreview() {
    PodcastsTheme {
        // The last hundred seconds are music: no break in the window hands over to a minute of clear
        // audio, so the button ends the episode instead of skipping into the outro.
        val segments = previewSegments(musicStartSec = 1100, musicEndSec = PREVIEW_EPISODE_SEC)
        MiniPlayer(
            artworkLoader = LocalContext.current.newArtworkLoader(),
            playerState =
                PlayerUiState(
                    currentEpisode =
                        EpisodeEntity(
                            id = "preview-episode",
                            podcastId = previewPodcast.id,
                            title = "An episode that ends on music",
                            description = "",
                            pubDate = 0L,
                            audioUrl = "",
                            duration = "20:00",
                            durationSec = PREVIEW_EPISODE_SEC.toLong(),
                            isDownloaded = true,
                        ),
                    currentPodcast = previewPodcast,
                    isPlaying = true,
                    currentPositionMs = 1_000_000L,
                    totalDurationMs = PREVIEW_EPISODE_SEC * 1000L,
                    audioSegments = segments,
                    audioCoverage = listOf(SecondRange(0, SecondRange.TO_END_OF_EPISODE)),
                    adSkip =
                        findAdSkip(
                            segments = segments,
                            positionSec = 1_000,
                            durationSec = PREVIEW_EPISODE_SEC,
                        ),
                ),
            onTogglePlayPause = {},
            onRewind15s = {},
            onForward30s = {},
            onSkipAds = {},
            onSeekTo = {},
            onOpenSpeedSheet = {},
            onStopPlayback = {},
            onClickPlayer = {},
        )
    }
}
