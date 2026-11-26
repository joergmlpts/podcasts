package org.joergmlpts.podcasts.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.joergmlpts.podcasts.R
import org.joergmlpts.podcasts.data.ai.SecondRange
import org.joergmlpts.podcasts.data.ai.MUSIC_BIT
import org.joergmlpts.podcasts.data.ai.SegmentBitmapBuilder
import org.joergmlpts.podcasts.data.ai.SPEECH_BIT
import org.joergmlpts.podcasts.data.ai.segmentRuns
import org.joergmlpts.podcasts.ui.theme.AudioBothAmber
import org.joergmlpts.podcasts.ui.theme.AudioMusicViolet
import org.joergmlpts.podcasts.ui.theme.AudioNeitherSlate
import org.joergmlpts.podcasts.ui.theme.AudioSpeechBlue
import org.joergmlpts.podcasts.ui.theme.PodcastsTheme

/** The colour a second's two-bit code is drawn with. */
private fun segmentColor(code: Int): Color = when (code) {
    SPEECH_BIT -> AudioSpeechBlue
    MUSIC_BIT -> AudioMusicViolet
    SPEECH_BIT or MUSIC_BIT -> AudioBothAmber
    else -> AudioNeitherSlate
}

/**
 * The close-up strip in the player: a ten-minute window that slides horizontally with the playhead
 * - five minutes of already-listened audio on the left, five minutes of upcoming audio on the
 * right. Tapping the strip seeks the player to the tapped second, so a tap left of the playhead
 * rewinds and a tap right of it forwards.
 *
 * The labels at either end name the episode clock at those edges, so they advance with the strip
 * instead of reading a constant "-5:00"/"+5:00" around the playhead.
 *
 * [covered] says which seconds of [segments] are real. While an episode is being analysed as it
 * plays, that is a moving set of ranges, and everything outside them is drawn as a faint band so
 * the strip visibly fills in rather than appearing all at once.
 */
@Composable
fun AudioSegmentScroller(
    segments: ByteArray,
    durationSec: Long,
    positionMs: Long,
    onSeekTo: (positionMs: Long) -> Unit,
    modifier: Modifier = Modifier,
    covered: List<SecondRange> = listOf(SecondRange(0, SecondRange.TO_END_OF_EPISODE)),
) {
    // The window spans the episode, not the analysed prefix, so it stays ten minutes wide even
    // while a while-playing run is still catching up on the rest of the file.
    val totalSeconds = stripSpanSeconds(segments, durationSec)
    if (totalSeconds <= 0) return

    val positionSec = (positionMs / 1000L).toInt().coerceIn(0, totalSeconds)
    val runs = remember(segments, totalSeconds) { segmentRuns(segments, totalSeconds) }
    val window = scrollWindow(totalSeconds, positionSec)
    // The player reports its position twice a second; the tween turns those steps into a glide.
    val windowStart = animateFloatAsState(
        targetValue = window.startSecond.toFloat(),
        animationSpec = tween(durationMillis = 500, easing = LinearEasing),
        label = "audio_strip_window_start"
    )
    // The animated offset is read only while painting and while handling a tap, never during
    // composition: the strip repaints each frame without recomposing, which keeps the tap gesture
    // recognizer alive across the scroll.
    var stripWidthPx by remember { mutableFloatStateOf(0f) }
    val scrollerDescription = stringResource(R.string.audio_scroller_description)
    val tapHint = stringResource(R.string.audio_scroller_tap_hint)
    // The Canvas draw callback is not a composable, so theme colours are read outside it.
    val tickColor = MaterialTheme.colorScheme.background
    val playheadColor = MaterialTheme.colorScheme.onSurface
    val pendingColor = AudioNeitherSlate.copy(alpha = 0.3f)

    Column(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
                .onSizeChanged { stripWidthPx = it.width.toFloat() }
                .pointerInput(window.seconds) {
                    detectTapGestures { tapOffset ->
                        onSeekTo(
                            secondAtTap(
                                windowStartSecond = windowStart.value,
                                windowSeconds = window.seconds,
                                stripWidthPx = stripWidthPx,
                                tapXPx = tapOffset.x,
                            ) * 1000L
                        )
                    }
                }
                .clip(RoundedCornerShape(4.dp))
                .semantics { contentDescription = scrollerDescription }
        ) {
            val windowStartSecond = windowStart.value
            val windowEnd = windowStartSecond + window.seconds
            val secondsPerPixel = window.seconds.toFloat() / size.width

            // Seconds that are not classified yet get a faint band, so the strip reads as "pending"
            // rather than as silence, and fills in as the analysis publishes more of the episode.
            drawRect(
                color = pendingColor,
                topLeft = Offset(0f, 0f),
                size = Size(size.width, size.height)
            )

            runs.forEach { run ->
                covered.forEach { span ->
                    // Only the part of a run that is inside both the window and a covered range.
                    val runStart = maxOf(
                        run.startSecond.toFloat(),
                        maxOf(windowStartSecond, span.startSecond.toFloat()),
                    )
                    val runEnd = minOf(
                        run.endSecond.toFloat(),
                        minOf(windowEnd, span.endSecond.toFloat()),
                    )
                    if (runEnd > runStart) {
                        drawRect(
                            color = segmentColor(run.code),
                            topLeft = Offset((runStart - windowStartSecond) / secondsPerPixel, 0f),
                            size = Size((runEnd - runStart) / secondsPerPixel, size.height)
                        )
                    }
                }
            }

            // Minute ticks give the band its scale now that it no longer spans the episode.
            var tick = (windowStartSecond.toInt() / 60) * 60
            while (tick < windowEnd) {
                val tickX = (tick - windowStartSecond) / secondsPerPixel
                if (tickX >= 0f) {
                    drawLine(
                        color = tickColor,
                        start = Offset(tickX, size.height * 0.72f),
                        end = Offset(tickX, size.height),
                        strokeWidth = 1f
                    )
                }
                tick += 60
            }

            // The playhead: a hairline in the theme's foreground, haloed in the background colour
            // so it stays visible over both the light and the dark bands.
            val playheadX = (positionSec - windowStartSecond) / secondsPerPixel
            drawLine(
                color = tickColor,
                start = Offset(playheadX, 0f),
                end = Offset(playheadX, size.height),
                strokeWidth = 4f
            )
            drawLine(
                color = playheadColor,
                start = Offset(playheadX, 0f),
                end = Offset(playheadX, size.height),
                strokeWidth = 2f
            )

            // Arrowheads capping the hairline, pointing in from both edges. Two pixels of line over a
            // busy coloured band is easy to lose; the triangles point at the same second from the
            // top and bottom, where no band colour competes with them. Sized off the strip's own
            // height so they scale with it, and haloed in the background colour exactly like the
            // line is, so they stay legible over the light and the dark bands alike.
            val headHeight = size.height * 0.26f
            val headHalfWidth = size.height * 0.20f
            val headHalo = 2f

            // Both heads in one path each: a halo pass in the background colour, then the same two
            // triangles in the foreground, which is how the hairline keeps itself legible over the
            // light and the dark bands.
            drawPath(
                path =
                    arrowheadPath(
                        playheadX = playheadX,
                        stripHeight = size.height,
                        headHeight = headHeight + headHalo,
                        headHalfWidth = headHalfWidth + headHalo,
                    ),
                color = tickColor,
            )
            drawPath(
                path =
                    arrowheadPath(
                        playheadX = playheadX,
                        stripHeight = size.height,
                        headHeight = headHeight,
                        headHalfWidth = headHalfWidth,
                    ),
                color = playheadColor,
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = formatEpisodeTime(window.startSecond),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 9.sp
            )
            Text(
                text = tapHint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 9.sp
            )
            Text(
                text = formatEpisodeTime(window.endSecond),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 9.sp
            )
        }

        AudioStripLegend()
    }
}

/** The colour key under either strip. */
@Composable
private fun AudioStripLegend(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StripLegendItem(
            color = AudioSpeechBlue,
            label = stringResource(R.string.audio_strip_speech)
        )
        StripLegendItem(
            color = AudioMusicViolet,
            label = stringResource(R.string.audio_strip_music)
        )
        StripLegendItem(
            color = AudioBothAmber,
            label = stringResource(R.string.audio_strip_both)
        )
    }
}

@Composable
private fun StripLegendItem(
    color: Color,
    label: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(color)
        )
        Spacer(modifier = Modifier.width(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 9.sp
        )
    }
}

/**
 * The two playhead arrowheads as a single path: one head pointing down from the top edge and one pointing
 * up from the bottom edge, both aimed at [playheadX] so they mark the same second the hairline does.
 *
 * Built once per pass rather than per head, so the halo and the foreground draw in [AudioSegmentScroller]
 * share the code and differ only in the size they ask for.
 */
private fun arrowheadPath(
    playheadX: Float,
    stripHeight: Float,
    headHeight: Float,
    headHalfWidth: Float,
): Path {
    val path = Path()
    // Top head, pointing down.
    path.moveTo(playheadX - headHalfWidth, 0f)
    path.lineTo(playheadX + headHalfWidth, 0f)
    path.lineTo(playheadX, headHeight)
    path.close()
    // Bottom head, pointing up.
    path.moveTo(playheadX - headHalfWidth, stripHeight)
    path.lineTo(playheadX + headHalfWidth, stripHeight)
    path.lineTo(playheadX, stripHeight - headHeight)
    path.close()
    return path
}

/** How long the synthetic preview episode is: twenty minutes, enough for the window to slide. */
private const val PREVIEW_EPISODE_SEC = 1200

/**
 * A synthetic episode for the preview: jingle, talk, an ad with music under the voice, silence,
 * outro song - the two-minute pattern repeated through [PREVIEW_EPISODE_SEC] seconds.
 */
private fun previewSegments(): ByteArray {
    val builder = SegmentBitmapBuilder(speechIndices = intArrayOf(0), musicIndices = intArrayOf(1))
    for (second in 0 until PREVIEW_EPISODE_SEC) {
        val code = when (second % 120) {
            in 0..4 -> MUSIC_BIT
            in 5..94 -> SPEECH_BIT
            in 95..104 -> SPEECH_BIT or MUSIC_BIT
            in 105..111 -> 0
            else -> MUSIC_BIT
        }
        builder.mark(second, code)
    }
    return builder.build()
}

@Preview(showBackground = true, widthDp = 360)
@Composable
private fun AudioSegmentScrollerPreview() {
    PodcastsTheme {
        Column(modifier = Modifier.padding(16.dp)) {
            // Ten minutes into a twenty-minute episode: the window has room to slide, so the
            // playhead sits in the middle with five minutes either side.
            AudioSegmentScroller(
                segments = previewSegments(),
                durationSec = PREVIEW_EPISODE_SEC.toLong(),
                positionMs = 600_000L,
                // Only the stretch around the playhead has been classified yet.
                covered = listOf(SecondRange(300, 900)),
                onSeekTo = {},
            )
        }
    }
}
