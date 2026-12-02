package org.joergmlpts.podcasts.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil.ImageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import org.joergmlpts.podcasts.data.repository.isNetworkAvailable

/**
 * The Coil loader this app draws cover art with.
 *
 * `respectCacheHeaders(false)` is what makes artwork survive a lost connection. Coil otherwise
 * re-reads the CDN's HTTP cache headers before it will serve the copy it already put on disk, and
 * artwork responses that send no `Cache-Control` are stale the moment they are fetched - so an
 * offline app would refuse bytes it has. With the check off, every cover fetched while online is
 * written to the disk cache whatever the server asked for, and it stays there until the cache needs
 * room for a newer one. The cost is a show that replaces its artwork *under the same URL* keeps
 * drawing the old copy; feeds normally version the URL, which makes new artwork a new entry.
 *
 * Build this once, when the app starts, and share it: the grid, the episode list, the player and
 * the add dialog then read one memory cache and one disk cache instead of four.
 */
fun Context.newArtworkLoader(): ImageLoader =
    ImageLoader.Builder(this)
        .respectCacheHeaders(enable = false)
        .build()

/**
 * The `model` to draw a podcast's cover art with: the feed's URL while there is a network to fetch
 * it from, and a cache-only request when there is not.
 *
 * A request is normally free to go online for its image, and offline that attempt fails before the
 * cached bytes are read. Saying "cache only" when the device has no network is what lets a card keep
 * the artwork it drew the last time the show was online. A cover that was never fetched while online
 * has nothing on disk to read, so the view's own placeholder stays the honest answer.
 *
 * An empty URL - a feed with no `itunes:image` - is passed through untouched, so the fallback the
 * view already draws for it is unchanged.
 */
@Composable
fun artworkModel(imageUrl: String?): Any? {
    val context = LocalContext.current
    if (imageUrl.isNullOrEmpty() || context.isNetworkAvailable()) return imageUrl

    return remember(imageUrl) {
        ImageRequest.Builder(context)
            .data(imageUrl)
            .networkCachePolicy(CachePolicy.DISABLED)
            .build()
    }
}
