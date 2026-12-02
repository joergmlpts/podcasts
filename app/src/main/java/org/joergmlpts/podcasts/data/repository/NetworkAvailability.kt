package org.joergmlpts.podcasts.data.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Whether this device currently has a network that can carry internet traffic.
 *
 * Shared by the repository, which skips feed fetches when it is false, and by the cover art, which
 * then reads the copy it already has on disk instead of asking for a round trip that cannot
 * succeed. A context with no connectivity manager - a test, or a device that refuses the query -
 * reports true, so nothing that could have been fetched is skipped on a guess.
 */
fun Context.isNetworkAvailable(): Boolean {
    val connectivityManager = (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
        ?: return true
    val activeNetwork = connectivityManager.activeNetwork ?: return false
    val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}
