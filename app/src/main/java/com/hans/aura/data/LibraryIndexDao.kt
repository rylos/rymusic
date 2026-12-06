package com.hans.aura.data

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery

/**
 * One indexed view of a library: a server, a user and the set of visible
 * libraries ([key]). Deleting the row deletes everything indexed under it, and a
 * write that arrives after that fails its foreign key instead of reviving it.
 */
@Entity(tableName = "index_scopes", indices = [Index("key", unique = true)])
data class IndexScope(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val key: String,
    /** False until the first full sync has finished; nothing is served before that. */
    val ready: Boolean = false,
    /** Server clock at the start of the last successful run; the next delta asks from here. */
    val watermarkMs: Long = 0,
    /** Device clock of the last successful run, for throttling and the Settings line. */
    val refreshedAtMs: Long = 0,
    /** Device clock of the last pass that read every item again. */
    val fullPassAtMs: Long = 0,
    /** Server total minus local rows right after a reconciliation; a later change means deletions. */
    val itemDrift: Int = 0
)

/** Sort and filter columns. The display payload lives apart so scans stay narrow. */
@Entity(
    tableName = "index_items",
    foreignKeys = [ForeignKey(
        entity = IndexScope::class, parentColumns = ["id"], childColumns = ["scopeId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [
        Index("scopeId", "kind", "id", unique = true),
        Index("scopeId", "kind", "sortName", "name"),
        Index("scopeId", "kind", "dateCreatedMs"),
        Index("scopeId", "kind", "playCount"),
        Index("scopeId", "kind", "runTimeTicks"),
        Index("scopeId", "kind", "album"),
        Index("scopeId", "kind", "albumArtist"),
        Index("scopeId", "kind", "favorite"),
        Index("scopeId", "kind", "atmos", "albumId")
    ]
)
data class IndexItem(
    @PrimaryKey(autoGenerate = true) val pk: Long = 0,
    val scopeId: Long,
    /** An [IndexKind]. Album artists are listed by their own endpoint, so they are their own kind. */
    val kind: String,
    val id: String,
    val name: String,
    /** The server's own SortName: articles, accents and number padding are already applied. */
    val sortName: String,
    val cleanName: String,
    val album: String?,
    val albumId: String?,
    /** Sort key for "Album artist": the first cleaned album artist name, as on the server. */
    val albumArtist: String?,
    val year: Int?,
    val dateCreatedMs: Long?,
    val runTimeTicks: Long?,
    val favorite: Boolean,
    val playCount: Int,
    val lastPlayedMs: Long?,
    val positionTicks: Long?,
    val atmos: Boolean
)

/** What a card or row needs to render, as a trimmed [JellyfinItem]. */
@Entity(
    tableName = "index_payloads",
    foreignKeys = [ForeignKey(
        entity = IndexItem::class, parentColumns = ["pk"], childColumns = ["itemPk"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class IndexPayload(@PrimaryKey val itemPk: Long, val json: String)

@Entity(
    tableName = "index_genres",
    primaryKeys = ["itemPk", "name"],
    foreignKeys = [ForeignKey(
        entity = IndexItem::class, parentColumns = ["pk"], childColumns = ["itemPk"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("cleanName")]
)
data class IndexGenre(val itemPk: Long, val name: String, val cleanName: String)

/** Performing and album artists of a track or album. */
@Entity(
    tableName = "index_artists",
    primaryKeys = ["itemPk", "cleanName", "albumArtist"],
    foreignKeys = [ForeignKey(
        entity = IndexItem::class, parentColumns = ["pk"], childColumns = ["itemPk"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("cleanName")]
)
data class IndexArtist(
    val itemPk: Long,
    val artistId: String,
    val name: String,
    val cleanName: String,
    val albumArtist: Boolean
)

/** Playlist rows in server order, repeats included. Keyed by id so a rewritten item keeps them. */
@Entity(
    tableName = "index_playlist_entries",
    primaryKeys = ["scopeId", "playlistId", "position"],
    foreignKeys = [ForeignKey(
        entity = IndexScope::class, parentColumns = ["id"], childColumns = ["scopeId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class IndexPlaylistEntry(
    val scopeId: Long,
    val playlistId: String,
    val position: Int,
    val itemId: String,
    val audio: Boolean,
    val playlistItemId: String?
)

object IndexKind {
    const val TRACK = "Audio"
    const val ALBUM = "MusicAlbum"
    const val ARTIST = "MusicArtist"
    const val PLAYLIST = "Playlist"
    const val ALBUM_ARTIST = "AlbumArtist"
}

data class IndexedItem(@Embedded val item: IndexItem, val json: String)

/** An item and everything derived from it, before it has a primary key. */
data class IndexRecord(
    val item: IndexItem,
    val json: String,
    val genres: List<IndexGenre>,
    val artists: List<IndexArtist>
)

data class IndexKey(val pk: Long, val kind: String, val id: String)

data class IndexUserData(
    val pk: Long,
    val kind: String,
    val id: String,
    val favorite: Boolean,
    val playCount: Int,
    val lastPlayedMs: Long?,
    val positionTicks: Long?
)

data class IndexGenreArt(val name: String, val itemPk: Long, val firstSort: String?)

data class IndexNameRow(val pk: Long, val name: String)

@Dao
interface LibraryIndexDao {
    // ---- Scopes ---------------------------------------------------------------
    @Query("SELECT * FROM index_scopes WHERE `key` = :key")
    fun scope(key: String): IndexScope?
    @Insert
    fun insertScope(scope: IndexScope): Long
    @Update
    fun updateScope(scope: IndexScope): Int
    @Query("DELETE FROM index_scopes WHERE `key` != :key")
    fun deleteOtherScopes(key: String)
    @Query("DELETE FROM index_scopes")
    fun deleteAllScopes()

    // ---- Reads ----------------------------------------------------------------
    @RawQuery
    fun selectPks(query: SupportSQLiteQuery): List<Long>
    @RawQuery
    fun selectCount(query: SupportSQLiteQuery): Int
    @Query("SELECT i.*, p.json FROM index_items i JOIN index_payloads p ON p.itemPk = i.pk WHERE i.pk IN (:pks)")
    fun load(pks: List<Long>): List<IndexedItem>
    @Query("SELECT i.*, p.json FROM index_items i JOIN index_payloads p ON p.itemPk = i.pk " +
        "WHERE i.scopeId = :scopeId AND i.kind = 'Audio' AND i.id IN (:ids)")
    fun loadTracks(scopeId: Long, ids: List<String>): List<IndexedItem>
    @Query("SELECT COUNT(*) FROM index_items WHERE scopeId = :scopeId AND kind IN (:kinds)")
    fun countKinds(scopeId: Long, kinds: List<String>): Int
    @Query("SELECT * FROM index_playlist_entries WHERE scopeId = :scopeId AND playlistId = :playlistId ORDER BY position")
    fun entries(scopeId: Long, playlistId: String): List<IndexPlaylistEntry>
    /** SQLite takes the other columns from the MIN row, i.e. the first track in title order. */
    @Query("SELECT g.name AS name, g.itemPk AS itemPk, MIN(i.sortName) AS firstSort FROM index_genres g " +
        "JOIN index_items i ON i.pk = g.itemPk WHERE i.scopeId = :scopeId AND i.kind = 'Audio' GROUP BY g.name")
    fun trackGenres(scopeId: Long): List<IndexGenreArt>

    @Query("SELECT MIN(a.name) FROM index_artists a JOIN index_items i ON i.pk = a.itemPk " +
        "WHERE i.scopeId = :scopeId AND i.kind = 'Audio' AND a.cleanName != '' GROUP BY a.cleanName ORDER BY a.cleanName")
    fun trackArtistNames(scopeId: Long): List<String>

    // ---- Sync -----------------------------------------------------------------
    @Query("SELECT i.*, p.json FROM index_items i JOIN index_payloads p ON p.itemPk = i.pk " +
        "WHERE i.scopeId = :scopeId AND i.id IN (:ids)")
    fun existing(scopeId: Long, ids: List<String>): List<IndexedItem>
    @Query("SELECT itemPk AS pk, name FROM index_genres WHERE itemPk IN (:pks)")
    fun genreNames(pks: List<Long>): List<IndexNameRow>
    @Query("SELECT pk, kind, id FROM index_items WHERE scopeId = :scopeId AND kind IN (:kinds)")
    fun keys(scopeId: Long, kinds: List<String>): List<IndexKey>
    @Query("SELECT pk, kind, id, favorite, playCount, lastPlayedMs, positionTicks FROM index_items " +
        "WHERE scopeId = :scopeId AND kind != 'AlbumArtist' AND id IN (:ids)")
    fun userData(scopeId: Long, ids: List<String>): List<IndexUserData>
    @Query("SELECT pk, kind, id FROM index_items WHERE scopeId = :scopeId AND favorite = 1 AND kind IN (:kinds)")
    fun favorites(scopeId: Long, kinds: List<String>): List<IndexKey>
    @Query("SELECT pk, kind, id FROM index_items i WHERE scopeId = :scopeId AND kind = 'Playlist' AND NOT EXISTS " +
        "(SELECT 1 FROM index_playlist_entries e WHERE e.scopeId = :scopeId AND e.playlistId = i.id)")
    fun playlistsWithoutEntries(scopeId: Long): List<IndexKey>
    @Query("DELETE FROM index_items WHERE pk IN (:pks)")
    fun deleteItems(pks: List<Long>)
    @Query("DELETE FROM index_playlist_entries WHERE scopeId = :scopeId AND playlistId = :playlistId")
    fun deleteEntries(scopeId: Long, playlistId: String)
    @Query("UPDATE index_items SET favorite = :favorite, playCount = :playCount, lastPlayedMs = :lastPlayedMs, " +
        "positionTicks = :positionTicks WHERE pk = :pk")
    fun setUserData(pk: Long, favorite: Boolean, playCount: Int, lastPlayedMs: Long?, positionTicks: Long?)

    // ---- Local mutations ------------------------------------------------------
    @Query("UPDATE index_items SET favorite = :favorite WHERE scopeId = :scopeId AND id = :id")
    fun setFavorite(scopeId: Long, id: String, favorite: Boolean)
    @Query("UPDATE index_items SET playCount = playCount + 1, lastPlayedMs = :atMs WHERE scopeId = :scopeId AND id = :id")
    fun recordPlay(scopeId: Long, id: String, atMs: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertItems(items: List<IndexItem>): List<Long>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertPayloads(rows: List<IndexPayload>)
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertGenres(rows: List<IndexGenre>)
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertArtists(rows: List<IndexArtist>)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertEntries(rows: List<IndexPlaylistEntry>)

    /**
     * Writes one page and returns the records that really changed. An existing item keeps its
     * primary key, so a list read that already holds the key still resolves it. [merge] gets the
     * stored and the incoming row and decides which user data wins.
     */
    @Transaction
    fun upsert(
        scopeId: Long,
        incoming: List<IndexRecord>,
        merge: (old: IndexItem?, new: IndexItem) -> IndexItem
    ): List<IndexRecord> {
        val existing = incoming.map { it.item.id }.distinct().chunked(MAX_ARGS)
            .flatMap { existing(scopeId, it) }.associateBy { it.item.kind to it.item.id }
        val records = incoming.distinctBy { it.item.kind to it.item.id }.map {
            it.copy(item = merge(existing[it.item.kind to it.item.id]?.item, it.item))
        }
        val genres = existing.values.map { it.item.pk }.chunked(MAX_ARGS)
            .flatMap { genreNames(it) }.groupBy({ it.pk }, { it.name })
        val changed = records.filter { record ->
            val old = existing[record.item.kind to record.item.id] ?: return@filter true
            old.item != record.item.copy(pk = old.item.pk) || old.json != record.json ||
                genres[old.item.pk].orEmpty().toSet() != record.genres.mapTo(HashSet()) { it.name }
        }
        if (changed.isEmpty()) return changed
        val pks = insertItems(changed.map { record ->
            record.item.copy(pk = existing[record.item.kind to record.item.id]?.item?.pk ?: 0)
        })
        insertPayloads(changed.mapIndexed { i, record -> IndexPayload(pks[i], record.json) })
        insertGenres(changed.flatMapIndexed { i, record -> record.genres.map { it.copy(itemPk = pks[i]) } })
        insertArtists(changed.flatMapIndexed { i, record -> record.artists.map { it.copy(itemPk = pks[i]) } })
        return changed
    }

    @Transaction
    fun replaceEntries(scopeId: Long, playlistId: String, rows: List<IndexPlaylistEntry>) {
        deleteEntries(scopeId, playlistId)
        insertEntries(rows)
    }

    @Transaction
    fun updateUserData(rows: List<IndexUserData>) =
        rows.forEach { setUserData(it.pk, it.favorite, it.playCount, it.lastPlayedMs, it.positionTicks) }

    @Transaction
    fun delete(scopeId: Long, keys: List<IndexKey>) {
        keys.map { it.pk }.chunked(MAX_ARGS).forEach { deleteItems(it) }
        keys.filter { it.kind == IndexKind.PLAYLIST }.forEach { deleteEntries(scopeId, it.id) }
    }

    companion object {
        /** SQLite allows 999 bound arguments before API 31. */
        const val MAX_ARGS = 500
    }
}

/** Adds the index tables next to the list cache; existing cached lists are kept. */
internal val LIBRARY_INDEX_MIGRATION = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE `index_scopes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `key` TEXT NOT " +
                "NULL, `ready` INTEGER NOT NULL, `watermarkMs` INTEGER NOT NULL, `refreshedAtMs` INTEGER NOT " +
                "NULL, `fullPassAtMs` INTEGER NOT NULL, `itemDrift` INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX `index_index_scopes_key` ON `index_scopes` (`key`)"
        )
        db.execSQL(
            "CREATE TABLE `index_items` (`pk` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `scopeId` " +
                "INTEGER NOT NULL, `kind` TEXT NOT NULL, `id` TEXT NOT NULL, `name` TEXT NOT NULL, `sortName` " +
                "TEXT NOT NULL, `cleanName` TEXT NOT NULL, `album` TEXT, `albumId` TEXT, `albumArtist` TEXT, " +
                "`year` INTEGER, `dateCreatedMs` INTEGER, `runTimeTicks` INTEGER, " +
                "`favorite` INTEGER NOT NULL, `playCount` INTEGER NOT NULL, " +
                "`lastPlayedMs` INTEGER, `positionTicks` INTEGER, `atmos` INTEGER NOT NULL, FOREIGN " +
                "KEY(`scopeId`) REFERENCES `index_scopes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX `index_index_items_scopeId_kind_id` ON `index_items` (`scopeId`, `kind`, " +
                "`id`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_sortName_name` ON `index_items` (`scopeId`, " +
                "`kind`, `sortName`, `name`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_dateCreatedMs` ON `index_items` (`scopeId`, " +
                "`kind`, `dateCreatedMs`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_playCount` ON `index_items` (`scopeId`, `kind`, " +
                "`playCount`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_runTimeTicks` ON `index_items` (`scopeId`, " +
                "`kind`, `runTimeTicks`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_album` ON `index_items` (`scopeId`, `kind`, " +
                "`album`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_albumArtist` ON `index_items` (`scopeId`, " +
                "`kind`, `albumArtist`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_favorite` ON `index_items` (`scopeId`, `kind`, " +
                "`favorite`)"
        )
        db.execSQL(
            "CREATE INDEX `index_index_items_scopeId_kind_atmos_albumId` ON `index_items` (`scopeId`, " +
                "`kind`, `atmos`, `albumId`)"
        )
        db.execSQL(
            "CREATE TABLE `index_payloads` (`itemPk` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY " +
                "KEY(`itemPk`), FOREIGN KEY(`itemPk`) REFERENCES `index_items`(`pk`) ON UPDATE NO ACTION ON " +
                "DELETE CASCADE )"
        )
        db.execSQL(
            "CREATE TABLE `index_genres` (`itemPk` INTEGER NOT NULL, `name` TEXT NOT NULL, `cleanName` " +
                "TEXT NOT NULL, PRIMARY KEY(`itemPk`, `name`), FOREIGN KEY(`itemPk`) REFERENCES " +
                "`index_items`(`pk`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
            "CREATE INDEX `index_index_genres_cleanName` ON `index_genres` (`cleanName`)"
        )
        db.execSQL(
            "CREATE TABLE `index_artists` (`itemPk` INTEGER NOT NULL, `artistId` TEXT NOT NULL, `name` " +
                "TEXT NOT NULL, `cleanName` TEXT NOT NULL, `albumArtist` INTEGER NOT NULL, PRIMARY " +
                "KEY(`itemPk`, `cleanName`, `albumArtist`), FOREIGN KEY(`itemPk`) REFERENCES " +
                "`index_items`(`pk`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
            "CREATE INDEX `index_index_artists_cleanName` ON `index_artists` (`cleanName`)"
        )
        db.execSQL(
            "CREATE TABLE `index_playlist_entries` (`scopeId` INTEGER NOT NULL, `playlistId` TEXT NOT " +
                "NULL, `position` INTEGER NOT NULL, `itemId` TEXT NOT NULL, `audio` INTEGER NOT NULL, " +
                "`playlistItemId` TEXT, PRIMARY KEY(`scopeId`, `playlistId`, `position`), FOREIGN " +
                "KEY(`scopeId`) REFERENCES `index_scopes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
    }
}
