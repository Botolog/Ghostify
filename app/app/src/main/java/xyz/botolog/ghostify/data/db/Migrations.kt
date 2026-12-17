package xyz.botolog.ghostify.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import timber.log.Timber

/**
 * Schema history.
 *
 * v1 — initial release: `playlists` + `songs` (no `settings` table, no `yt_id`
 *      column, songs indexed by a plain `playlist_id` index only).
 * v2 — adds:
 *      - `songs.yt_id` (YouTube id resolved during download);
 *      - `UNIQUE(playlist_id, spotify_id)` so re-syncs cannot duplicate tracks;
 *      - composite indexes `(playlist_id, position)` and `(playlist_id, status)`
 *        for the ordered track list and status-filtered queries;
 *      - the `settings` key/value table.
 * v3 — adds `songs.error` (last download failure reason, consumed by the
 *      download manager's retry UI).
 * v4 — adds `playlists.sort_order` for user-defined sort position.
 * v5 — adds `playlists.origin` (Spotify / YouTube) and changes the unique
 *      index on `spotify_id` to `(spotify_id, origin)` so the same id can
 *      appear once per origin.
 * v6 — adds `songs.lyrics` (song lyrics fetched from a lyrics provider).
 * v7 — adds lyrics metadata (`lyrics_source`, `lyrics_edited`), YouTube
 *      metadata (`yt_url`, `yt_name`, `yt_channel`), and download metadata
 *      (`bitrate`, `file_size`, `downloaded_at`).
 * v8 — adds `cover_art_local_path` to `songs` and `playlists` for offline artwork.
 * v9 — adds the playlist's saved track sort: `playlists.sort_field` (the sort
 *      option's storage token) and `playlists.sort_descending` (ascending or
 *      descending). Existing rows default to playlist order ascending, which is
 *      the order their `songs.position` values already hold, so upgrading never
 *      re-sorts a playlist.
 * v10 — adds `songs.metadata_edited` (whether the user manually edited the
 *       display title/artists/album, so a re-sync preserves those edits instead
 *       of overwriting them with the remote values). Existing rows default to
 *       `false`, i.e. not user-edited.
 *
 * The migration is a single Room transaction, so it is atomic: if any step fails
 * SQLite rolls the whole upgrade back and the database is left at the previous
 * version.
 *
 * The statements are kept in one place ([MIGRATION_*_STATEMENTS]) so the Room
 * [Migration] and the JVM (sqlite-jdbc) migration test share the exact same SQL.
 */
object Migrations {

    /** The v1 → v2 DDL, in dependency order. */
    val MIGRATION_1_2_STATEMENTS: List<String> = listOf(
        // 1. New column — nullable, so no backfill of existing rows is required.
        "ALTER TABLE songs ADD COLUMN yt_id TEXT",
        // 2. Replace the coarse playlist index with targeted composite indexes.
        "DROP INDEX index_songs_playlist_id",
        "CREATE UNIQUE INDEX index_songs_playlist_id_spotify_id ON songs (playlist_id, spotify_id)",
        "CREATE INDEX index_songs_playlist_id_position ON songs (playlist_id, position)",
        "CREATE INDEX index_songs_playlist_id_status ON songs (playlist_id, status)",
        // 3. Settings key/value store.
        "CREATE TABLE IF NOT EXISTS `settings` (`key` TEXT NOT NULL, `value` TEXT NOT NULL, " +
            "PRIMARY KEY(`key`))",
    )

    /** v1 → v2 migration. */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_1_2.migrate")
            MIGRATION_1_2_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** The v2 → v3 DDL. Single nullable column — no backfill required. */
    val MIGRATION_2_3_STATEMENTS: List<String> = listOf(
        "ALTER TABLE songs ADD COLUMN error TEXT",
    )

    /** v2 → v3 migration. */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_2_3.migrate")
            MIGRATION_2_3_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** The v3 → v4 DDL. Adds user-defined sort order to playlists. */
    val MIGRATION_3_4_STATEMENTS: List<String> = listOf(
        "ALTER TABLE playlists ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0",
    )

    /** v3 → v4 migration. */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_3_4.migrate")
            MIGRATION_3_4_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** The v4 → v5 DDL. Adds `origin` column and remaps the unique index. */
    val MIGRATION_4_5_STATEMENTS: List<String> = listOf(
        "ALTER TABLE playlists ADD COLUMN origin TEXT NOT NULL DEFAULT 'SPOTIFY'",
        // Drop the old single-column unique index and recreate as (spotify_id, origin).
        "DROP INDEX index_playlists_spotify_id",
        "CREATE UNIQUE INDEX index_playlists_spotify_id_origin ON playlists (spotify_id, origin)",
    )

    /** v4 → v5 migration. */
    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_4_5.migrate")
            MIGRATION_4_5_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** The v5 → v6 DDL. Adds lyrics column — nullable, no backfill required. */
    val MIGRATION_5_6_STATEMENTS: List<String> = listOf(
        "ALTER TABLE songs ADD COLUMN lyrics TEXT",
    )

    /** v5 → v6 migration. */
    val MIGRATION_5_6: Migration = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_5_6.migrate")
            MIGRATION_5_6_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** The v6 → v7 DDL. Adds lyrics metadata, YouTube metadata, and download metadata. */
    val MIGRATION_6_7_STATEMENTS: List<String> = listOf(
        "ALTER TABLE songs ADD COLUMN lyrics_source TEXT",
        "ALTER TABLE songs ADD COLUMN lyrics_edited INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE songs ADD COLUMN yt_url TEXT",
        "ALTER TABLE songs ADD COLUMN yt_name TEXT",
        "ALTER TABLE songs ADD COLUMN yt_channel TEXT",
        "ALTER TABLE songs ADD COLUMN bitrate INTEGER",
        "ALTER TABLE songs ADD COLUMN file_size INTEGER",
        "ALTER TABLE songs ADD COLUMN downloaded_at INTEGER",
    )

    /** v6 → v7 migration. */
    val MIGRATION_6_7: Migration = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_6_7.migrate")
            MIGRATION_6_7_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** The v7 → v8 DDL. Adds local cover art paths for offline artwork. */
    val MIGRATION_7_8_STATEMENTS: List<String> = listOf(
        "ALTER TABLE songs ADD COLUMN cover_art_local_path TEXT",
        "ALTER TABLE playlists ADD COLUMN cover_art_local_path TEXT",
    )

    /** v7 → v8 migration. */
    val MIGRATION_7_8: Migration = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_7_8.migrate")
            MIGRATION_7_8_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /**
     * The v8 → v9 DDL. Adds the playlist's saved track sort: the sort field token and
     * its direction.
     *
     * Both columns are `NOT NULL` with a column-level default, so the `ALTER` backfills
     * every existing playlist row with playlist order ascending — the order its
     * `songs.position` values already describe, so no playlist is re-sorted by the upgrade
     * and no row is left with a missing sort.
     */
    val MIGRATION_8_9_STATEMENTS: List<String> = listOf(
        "ALTER TABLE playlists ADD COLUMN sort_field TEXT NOT NULL DEFAULT 'playlist_order'",
        "ALTER TABLE playlists ADD COLUMN sort_descending INTEGER NOT NULL DEFAULT 0",
    )

    /** v8 → v9 migration. */
    val MIGRATION_8_9: Migration = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_8_9.migrate")
            MIGRATION_8_9_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /**
     * The v9 → v10 DDL. Adds the user-edit provenance flag for display metadata.
     *
     * `NOT NULL` with a column-level default of `0`, so the `ALTER` backfills every
     * existing song as "not user-edited": a re-sync keeps deriving its title/artists/
     * album from the remote origin until the user saves an edit through the info dialog.
     */
    val MIGRATION_9_10_STATEMENTS: List<String> = listOf(
        "ALTER TABLE songs ADD COLUMN metadata_edited INTEGER NOT NULL DEFAULT 0",
    )

    /** v9 → v10 migration. */
    val MIGRATION_9_10: Migration = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_9_10.migrate")
            MIGRATION_9_10_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /**
     * The v10 → v11 DDL. Adds mStream server linkage:
     *  - `playlists.mstream_playlist_name`: the linked server playlist name;
     *  - `songs.mstream_filepath`: the track's virtual path on the server.
     */
    val MIGRATION_10_11_STATEMENTS: List<String> = listOf(
        "ALTER TABLE playlists ADD COLUMN mstream_playlist_name TEXT",
        "ALTER TABLE songs ADD COLUMN mstream_filepath TEXT",
    )

    /** v10 → v11 migration. */
    val MIGRATION_10_11: Migration = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            Timber.d("Migrations.MIGRATION_10_11.migrate")
            MIGRATION_10_11_STATEMENTS.forEach { db.execSQL(it) }
        }
    }

    /** All migrations in order, passed to [Room.databaseBuilder]. */
    val ALL: Array<Migration> = arrayOf(
        MIGRATION_1_2,
        MIGRATION_2_3,
        MIGRATION_3_4,
        MIGRATION_4_5,
        MIGRATION_5_6,
        MIGRATION_6_7,
        MIGRATION_7_8,
        MIGRATION_8_9,
        MIGRATION_9_10,
        MIGRATION_10_11,
    )
}
