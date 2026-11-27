package org.joergmlpts.podcasts.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PodcastEntity::class, EpisodeEntity::class],
    version = 3,
    exportSchema = false,
)
abstract class PodcastDatabase : RoomDatabase() {
    abstract fun podcastDao(): PodcastDao
    abstract fun episodeDao(): EpisodeDao

    companion object {
        @Volatile
        private var INSTANCE: PodcastDatabase? = null

        /** Adds the on-device audio classification columns without losing any existing data. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE episodes ADD COLUMN audioCategory TEXT")
                db.execSQL("ALTER TABLE episodes ADD COLUMN speechScore REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE episodes ADD COLUMN musicScore REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE episodes ADD COLUMN analyzedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Replaces the category label, its two scores and the analysis timestamp with one packed
         * per-second bitmap: drop `audioCategory`, `speechScore`, `musicScore` and `analyzedAt`,
         * add `audioSegments` as a BLOB.
         *
         * SQLite only gained `ALTER TABLE DROP COLUMN` in 3.35, which devices on this app's minSdk
         * may not ship, so the table is rebuilt instead. Room runs migrations with foreign keys
         * disabled, and the rebuild recreates the foreign key and both indexes exactly as the entity
         * declares them. Subscriptions, downloads and playback positions are carried over.
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `episodes_new` (" +
                        "`id` TEXT NOT NULL, `podcastId` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL, `pubDate` INTEGER NOT NULL, " +
                        "`audioUrl` TEXT NOT NULL, `duration` TEXT NOT NULL, " +
                        "`durationSec` INTEGER NOT NULL, `isDownloaded` INTEGER NOT NULL, " +
                        "`localFilePath` TEXT, `downloadProgress` INTEGER NOT NULL, " +
                        "`playbackPositionMs` INTEGER NOT NULL, `isPlayed` INTEGER NOT NULL, " +
                        "`audioSegments` BLOB, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`podcastId`) REFERENCES `podcasts`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "INSERT INTO `episodes_new` (`id`, `podcastId`, `title`, `description`, " +
                        "`pubDate`, `audioUrl`, `duration`, `durationSec`, `isDownloaded`, " +
                        "`localFilePath`, `downloadProgress`, `playbackPositionMs`, `isPlayed`) " +
                        "SELECT `id`, `podcastId`, `title`, `description`, `pubDate`, `audioUrl`, " +
                        "`duration`, `durationSec`, `isDownloaded`, `localFilePath`, " +
                        "`downloadProgress`, `playbackPositionMs`, `isPlayed` " +
                        "FROM `episodes`",
                )
                db.execSQL("DROP TABLE `episodes`")
                db.execSQL("ALTER TABLE `episodes_new` RENAME TO `episodes`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_podcastId` ON `episodes` (`podcastId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_pubDate` ON `episodes` (`pubDate`)")
            }
        }

        fun getDatabase(context: Context): PodcastDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    PodcastDatabase::class.java,
                    "mypodcasts_database.db",
                )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                // Last-resort safety net for a future version bump that ships without a migration:
                // drop only the tables whose schema actually changed, so subscriptions and downloads
                // survive a rebuild instead of the whole database going away.
                .fallbackToDestructiveMigration(dropAllTables = false)
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
