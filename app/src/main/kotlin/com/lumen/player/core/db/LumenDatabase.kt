package com.lumen.player.core.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

const val DATABASE_NAME = "lumen.db"

@Database(
    entities = [
        TrackEntity::class, ArtistEntity::class, TrackArtistEntity::class, AlbumEntity::class, PlaylistEntity::class,
        PlaylistTrackEntity::class, PlayEventEntity::class, DownloadJobEntity::class, RecommendationEntity::class,
        WeatherHourEntity::class,
    ],
    version = 6,
    exportSchema = false,
)
abstract class LumenDatabase : RoomDatabase() {
    abstract fun trackDao(): TrackDao
    abstract fun trackArtistDao(): TrackArtistDao
    abstract fun artistDao(): ArtistDao
    abstract fun albumDao(): AlbumDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun playEventDao(): PlayEventDao
    abstract fun downloadJobDao(): DownloadJobDao
    abstract fun statsDao(): StatsDao
    abstract fun recommendationDao(): RecommendationDao
    abstract fun weatherDao(): WeatherDao
}

// 2: playlists can keep their songs out of the library views
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE playlists ADD COLUMN hide_songs INTEGER NOT NULL DEFAULT 0")
    }
}

// 3: artists and albums can keep their songs out of the library views too
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE artists ADD COLUMN hide_songs INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE albums ADD COLUMN hide_songs INTEGER NOT NULL DEFAULT 0")
    }
}

// 4: "For you" recommendations
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `recommendations` (`deezer_id` INTEGER NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, " +
                "`album` TEXT, `cover_url` TEXT, `cover_big` TEXT, `duration_ms` INTEGER NOT NULL, `video_id` TEXT, `reason` TEXT NOT NULL, " +
                "`new_artist` INTEGER NOT NULL, `position` INTEGER NOT NULL, `in_list` INTEGER NOT NULL, `feedback` TEXT NOT NULL, " +
                "`created_at` INTEGER NOT NULL, PRIMARY KEY(`deezer_id`))"
        )
    }
}

// 5: plays remember if the user picked the song; weather hours for Smart play
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE play_events ADD COLUMN user_picked INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `weather_hours` (`hour` INTEGER NOT NULL, `kind` TEXT NOT NULL, `temp_c` REAL NOT NULL, " +
                "`is_day` INTEGER NOT NULL, PRIMARY KEY(`hour`))"
        )
    }
}

// 6: songs remember their energy (measured from the audio)
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE tracks ADD COLUMN energy REAL")
    }
}

// Room opens the file on the first query, so a restore can copy the snapshot in before that
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): LumenDatabase =
        Room.databaseBuilder(context, LumenDatabase::class.java, DATABASE_NAME).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).build()

    @Provides fun trackDao(db: LumenDatabase) = db.trackDao()
    @Provides fun trackArtistDao(db: LumenDatabase) = db.trackArtistDao()
    @Provides fun artistDao(db: LumenDatabase) = db.artistDao()
    @Provides fun albumDao(db: LumenDatabase) = db.albumDao()
    @Provides fun playlistDao(db: LumenDatabase) = db.playlistDao()
    @Provides fun playEventDao(db: LumenDatabase) = db.playEventDao()
    @Provides fun downloadJobDao(db: LumenDatabase) = db.downloadJobDao()
    @Provides fun statsDao(db: LumenDatabase) = db.statsDao()
    @Provides fun recommendationDao(db: LumenDatabase) = db.recommendationDao()
    @Provides fun weatherDao(db: LumenDatabase) = db.weatherDao()
}
