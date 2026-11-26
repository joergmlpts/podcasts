package org.joergmlpts.podcasts.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "episodes",
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["id"],
            childColumns = ["podcastId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index(value = ["podcastId"]), Index(value = ["pubDate"])]
)
data class EpisodeEntity(
    @PrimaryKey val id: String, // guid or hash of audioUrl
    val podcastId: String,
    val title: String,
    val description: String,
    val pubDate: Long, // Epoch timestamp for sorting descending
    val audioUrl: String,
    val duration: String,
    val durationSec: Long = 0L,
    val isDownloaded: Boolean = false,
    val localFilePath: String? = null,
    val downloadProgress: Int = 0,
    val playbackPositionMs: Long = 0L,
    val isPlayed: Boolean = false,
    // Per-second speech/music flags from the on-device classifier: two bits per second
    // (00 neither, 01 speech, 10 music, 11 both), packed four seconds per byte, or null when this
    // episode has never been analysed. See org.joergmlpts.podcasts.data.ai.AudioSegmentBitmap for
    // the layout and accessors.
    val audioSegments: ByteArray? = null
) {
    // A data class compares ByteArray by reference; compare the bytes so copies of a row stay equal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EpisodeEntity) return false
        return id == other.id &&
            podcastId == other.podcastId &&
            title == other.title &&
            description == other.description &&
            pubDate == other.pubDate &&
            audioUrl == other.audioUrl &&
            duration == other.duration &&
            durationSec == other.durationSec &&
            isDownloaded == other.isDownloaded &&
            localFilePath == other.localFilePath &&
            downloadProgress == other.downloadProgress &&
            playbackPositionMs == other.playbackPositionMs &&
            isPlayed == other.isPlayed &&
            audioSegments.contentEquals(other.audioSegments)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + podcastId.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + description.hashCode()
        result = 31 * result + pubDate.hashCode()
        result = 31 * result + audioUrl.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + durationSec.hashCode()
        result = 31 * result + isDownloaded.hashCode()
        result = 31 * result + (localFilePath?.hashCode() ?: 0)
        result = 31 * result + downloadProgress
        result = 31 * result + playbackPositionMs.hashCode()
        result = 31 * result + isPlayed.hashCode()
        result = 31 * result + (audioSegments?.contentHashCode() ?: 0)
        return result
    }
}
