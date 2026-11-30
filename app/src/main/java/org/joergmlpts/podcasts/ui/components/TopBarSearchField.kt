package org.joergmlpts.podcasts.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.joergmlpts.podcasts.ui.theme.PodcastsTheme

/**
 * The title-search control of a top app bar, shown to the left of the refresh button on both the
 * podcast grid and a podcast's episode screen.
 *
 * It has two states, and which one is on screen is the listener's only cue that a filter is
 * running: a plain search icon button while nothing is being searched for, and an editable box
 * once there is a query - or once the icon has been tapped to say "I am about to type". Clearing
 * the query puts the button back, so the grid and the episode list are never left showing a
 * filtered view the listener forgot about.
 *
 * Both screens render this one control so their app bars cannot drift apart.
 */
@Composable
fun TopBarSearchField(
    query: String,
    isEntryOpen: Boolean,
    onOpenEntry: () -> Unit,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    hint: String,
) {
    if (query.isBlank() && !isEntryOpen) {
        IconButton(onClick = onOpenEntry) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = "Search titles",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        // The width is not optional: a text field otherwise expands to the app bar's full width
        // (OutlinedTextFieldDefaults.MinWidth is 280.dp), which would push the refresh and
        // add/delete buttons out of the bar.
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            placeholder = {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            },
            trailingIcon = {
                IconButton(onClick = onClearQuery) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Clear search",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            modifier = Modifier.widthIn(min = 112.dp, max = 168.dp),
        )
    }
}

@Preview(showBackground = true, widthDp = 360)
@Composable
private fun TopBarSearchFieldCollapsedPreview() {
    PodcastsTheme {
        // Nothing searched for yet: the bar keeps its refresh and add buttons and spends no
        // width on a box nobody is typing into.
        Row(
            modifier = Modifier.padding(8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TopBarSearchField(
                query = "",
                isEntryOpen = false,
                onOpenEntry = {},
                onQueryChange = {},
                onClearQuery = {},
                hint = "Filter show titles",
            )
            IconButton(onClick = {}) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh Feeds")
            }
            IconButton(onClick = {}) {
                Icon(Icons.Default.Add, contentDescription = "Add Podcast RSS")
            }
        }
    }
}

@Preview(showBackground = true, widthDp = 360)
@Composable
private fun TopBarSearchFieldExpandedPreview() {
    PodcastsTheme {
        Row(
            modifier = Modifier.padding(8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TopBarSearchField(
                query = "Fresh Air",
                isEntryOpen = true,
                onOpenEntry = {},
                onQueryChange = {},
                onClearQuery = {},
                hint = "Filter show titles",
            )
            IconButton(onClick = {}) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh Feeds")
            }
            IconButton(onClick = {}) {
                Icon(Icons.Default.Add, contentDescription = "Add Podcast RSS")
            }
        }
    }
}
