package com.readlater.app

import android.app.Application
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.readlater.app.data.ApiClient
import com.readlater.app.data.AppDatabase
import com.readlater.app.data.PodcastFiles
import com.readlater.app.data.Repository
import com.readlater.app.data.Settings

/** v1 → v2: reading-time/progress stats columns. */
private val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN wordCount INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE articles ADD COLUMN paragraphCount INTEGER NOT NULL DEFAULT 0")
    }
}

/** v2 → v3: listening position tracked separately from the scroll position. */
private val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN ttsParagraph INTEGER NOT NULL DEFAULT 0")
    }
}

/** v3 → v4: thumbnail image URL for the article list. */
private val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN imageUrl TEXT")
    }
}

/** v4 → v5: original publish date. */
private val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN publishedAt INTEGER")
    }
}

/** v5 → v6: how the article was saved (source), for diagnosing parse failures. */
private val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN source TEXT")
    }
}

/** v6 → v7: when an article was archived, so the Archive tab can order by it.
 *  Backfill already-archived rows with updatedAt — the best available proxy. */
private val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN archivedAt INTEGER")
        db.execSQL("UPDATE articles SET archivedAt = updatedAt WHERE archived = 1")
    }
}

/** v7 → v8: the server's "this save didn't work" flag, so the phone can keep
 *  those out of the list too. Both default to "fine" until the next sync says. */
private val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN problem INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE articles ADD COLUMN problemDetail TEXT")
    }
}

/** v8 → v9: an index on url. Looking an article up by url (PodcastFiles.sweep,
 *  once per stored episode per sync) otherwise scanned the whole table, and
 *  these rows carry their html inline. */
private val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS index_articles_url ON articles(url)")
    }
}

/** v9 → v10: where a feed episode's audio can be fetched from. */
private val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE articles ADD COLUMN audioUrl TEXT")
    }
}

/**
 * Application class doubling as a tiny manual DI container.
 * All singletons are created lazily on first use.
 */
class ReadLaterApp : Application() {

    companion object {
        /**
         * Fresh on every process start. Saved UI state (rememberSaveable) also
         * comes back after the system kills the process, but state that depends
         * on *data* does not: a restored LazyListState resolves against an empty
         * list while the article body is still loading and silently collapses to
         * the top. A saved Boolean saying "the view is already positioned" then
         * vouches for a scroll position that no longer exists. Screens compare
         * this token to tell "same process, genuinely still positioned" from
         * "new process, position it again".
         */
        val PROCESS_TOKEN: String = java.util.UUID.randomUUID().toString()
    }

    override fun onCreate() {
        super.onCreate()
        // File-backed so the log outlives a process kill (see TtsService.logDbg).
        com.readlater.app.tts.TtsService.initDebugLog(this)
        // Hark downloads finished episodes in the background on Wi-Fi.
        if (BuildConfig.PODCAST_APP) runCatching { EpisodeDownloadJob.schedule(this) }
    }

    val database: AppDatabase by lazy {
        Room.databaseBuilder(this, AppDatabase::class.java, "readlater.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .fallbackToDestructiveMigration()
            .build()
    }

    val settings: Settings by lazy { Settings(this) }

    val apiClient: ApiClient by lazy { ApiClient(settings) }

    /** Episodes shared into the app, kept for playing as audio. */
    val podcastFiles: PodcastFiles by lazy { PodcastFiles(java.io.File(filesDir, "podcasts")) }

    val repository: Repository by lazy { Repository(database, apiClient, settings, podcastFiles) }
}
