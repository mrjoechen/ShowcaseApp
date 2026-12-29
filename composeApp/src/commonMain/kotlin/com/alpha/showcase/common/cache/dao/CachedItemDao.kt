package com.alpha.showcase.common.cache.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import com.alpha.showcase.common.cache.entity.CachedItem

data class CachedMediaChange(val path: String, val removed: Boolean, val modified: Boolean)

// Every paged query below orders by (sort column, path): name/modified_time are
// not unique (duplicate file names across folders, equal timestamps), so without
// the unique `path` tiebreaker SQLite gives no stable total order and LIMIT/OFFSET
// windows could repeat or skip rows between calls.

@Dao
interface CachedItemDao {
    @Query("DELETE FROM cached_items WHERE source_type = :sourceType AND source_key = :sourceKey")
    suspend fun deleteBySource(sourceType: String, sourceKey: String)


    /**
     * IGNORE — not REPLACE — on the (source, key, path, sync_version) unique
     * index. REPLACE deletes and re-inserts, assigning the row a NEW autoincrement
     * id; first-sync snapshot sessions page `ORDER BY id` on the assumption that
     * ids only ever APPEND, so a path re-returned by a later batch would move to
     * the end and shift already-served OFFSET windows. With IGNORE the first
     * occurrence wins and existing ids never change.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOrIgnore(items: List<CachedItem>): List<Long>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        ORDER BY is_directory DESC, name COLLATE NOCASE ASC, path ASC
        """
    )
    suspend fun getBySource(sourceType: String, sourceKey: String): List<CachedItem>

    /**
     * Version-pinned variant of [getBySource]. Required now that multiple
     * sync_versions of the same path can coexist during a re-sync — an unversioned
     * read would return duplicate paths.
     */
    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        ORDER BY is_directory DESC, name COLLATE NOCASE ASC, path ASC
        """
    )
    suspend fun getBySourceVersion(sourceType: String, sourceKey: String, syncVersion: Long): List<CachedItem>

    /**
     * Compare both generations in one SQLite snapshot. The unique source/path/version
     * index finds the counterpart. Missing matches represent additions or removals.
     * For modified pairs only emit the new side. Ignore cache timestamps and row ids.
     */
    @Query(
        """
        SELECT item.path, item.sync_version = :oldVersion AS removed, other.id IS NOT NULL AS modified
        FROM cached_items AS item
        LEFT JOIN cached_items AS other
          ON other.source_type = item.source_type AND other.source_key = item.source_key
         AND other.path = item.path
         AND other.sync_version = CASE WHEN item.sync_version = :oldVersion THEN :newVersion ELSE :oldVersion END
         AND other.is_directory = 0 AND other.media_kind BETWEEN 1 AND :maxMediaKind
        WHERE item.source_type = :sourceType AND item.source_key = :sourceKey
          AND item.sync_version IN (:oldVersion, :newVersion)
          AND item.is_directory = 0 AND item.media_kind BETWEEN 1 AND :maxMediaKind
          AND (other.id IS NULL OR (item.sync_version = :newVersion AND (
               item.name != other.name OR item.size != other.size
            OR item.mime_type != other.mime_type OR item.media_kind != other.media_kind
            OR item.modified_time != other.modified_time OR item.metadata IS NOT other.metadata
          )))
        """
    )
    suspend fun mediaChanges(
        sourceType: String,
        sourceKey: String,
        oldVersion: Long,
        newVersion: Long,
        maxMediaKind: Int,
    ): List<CachedMediaChange>

    @Query(
        """
        DELETE FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey AND sync_version != :syncVersion
        """
    )
    suspend fun deleteBySourceAndOldSyncVersion(sourceType: String, sourceKey: String, syncVersion: Long)

    /**
     * Deletes all of a source's rows EXCEPT the two given versions. Used by the
     * commit switch to keep the previous committed version alive as a grace copy
     * for read sessions still pinned to it, while purging anything older.
     */
    @Query(
        """
        DELETE FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version NOT IN (:keepVersion, :graceVersion)
        """
    )
    suspend fun deleteBySourceExceptVersions(
        sourceType: String,
        sourceKey: String,
        keepVersion: Long,
        graceVersion: Long,
    )

    @Query(
        """
        DELETE FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey AND sync_version = :syncVersion
        """
    )
    suspend fun deleteBySourceAndSyncVersion(sourceType: String, sourceKey: String, syncVersion: Long)

    // A new reservation supersedes uncommitted batches in the same transaction.
    // Keep the immediately preceding cold preview until its reader can hand off.
    @Query(
        """
        DELETE FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
          AND sync_version > :committedVersion AND sync_version != :previewVersion
        """
    )
    suspend fun deleteAbandonedBatches(
        sourceType: String, sourceKey: String, committedVersion: Long, previewVersion: Long,
    )

    // Seek past the last matched row. OFFSET would re-read the whole prefix on
    // every batch. SQLite stores the row id after the source/key index columns.
    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
          AND sync_version = :syncVersion AND id > :afterId
        ORDER BY id LIMIT :limit
        """
    )
    suspend fun nextListingBatch(
        sourceType: String, sourceKey: String, syncVersion: Long, afterId: Long, limit: Int,
    ): List<CachedItem>

    @Query(
        """
        INSERT INTO cached_items (
            source_type, source_key, parent_path, name, path, is_directory, size, mime_type,
            media_kind, modified_time, created_at, last_accessed, is_recursive, metadata, sync_version, shuffle_key
        )
        SELECT source_type, source_key, parent_path, name, path, is_directory, size, mime_type,
            media_kind, modified_time, created_at, last_accessed, is_recursive, metadata, :newVersion, shuffle_key
        FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
          AND sync_version = :oldVersion AND id > :afterId AND id <= :throughId
        ORDER BY id
        """
    )
    suspend fun copyListingPrefix(
        sourceType: String, sourceKey: String, oldVersion: Long, newVersion: Long, afterId: Long, throughId: Long,
    )

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        """
    )
    suspend fun countBySource(sourceType: String, sourceKey: String): Int

    /**
     * Highest generation ever persisted for one source, including committed,
     * grace, abandoned, and partially-written rows. A restarted process must
     * allocate above this floor so (source, path, sync_version) can never collide
     * with an older process's row.
     */
    @Query(
        """
        SELECT MAX(sync_version) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        """
    )
    suspend fun maxSyncVersionBySource(sourceType: String, sourceKey: String): Long?

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM cached_items
            WHERE source_type = :sourceType AND source_key = :sourceKey
            AND sync_version = :syncVersion
            LIMIT 1
        )
        """
    )
    suspend fun hasAnyBySourceVersion(sourceType: String, sourceKey: String, syncVersion: Long): Boolean

    @Query(
        """
        SELECT COALESCE(MAX(id), 0) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey AND sync_version = :syncVersion
        """
    )
    suspend fun snapshotMaxId(sourceType: String, sourceKey: String, syncVersion: Long): Long

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND id <= :snapshotMaxId
        """
    )
    suspend fun countSnapshotMedia(
        sourceType: String,
        sourceKey: String,
        syncVersion: Long,
        maxMediaKind: Int,
        snapshotMaxId: Long,
    ): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0
        AND media_kind = 1
        """
    )
    suspend fun countImagesBySourceVersion(sourceType: String, sourceKey: String, syncVersion: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0
        AND media_kind IN (1, 2)
        """
    )
    suspend fun countMediaBySourceVersion(sourceType: String, sourceKey: String, syncVersion: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind = 1
        """
    )
    suspend fun countImagesBySource(sourceType: String, sourceKey: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind IN (1, 2)
        """
    )
    suspend fun countMediaBySource(sourceType: String, sourceKey: String): Int

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind = 1
        ORDER BY name COLLATE NOCASE ASC, path ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByNameAsc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind = 1
        ORDER BY name COLLATE NOCASE DESC, path DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByNameDesc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind = 1
        ORDER BY modified_time ASC, path ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByDateAsc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind = 1
        ORDER BY modified_time DESC, path DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByDateDesc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind IN (1, 2)
        ORDER BY name COLLATE NOCASE ASC, path ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByNameAsc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind IN (1, 2)
        ORDER BY name COLLATE NOCASE DESC, path DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByNameDesc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind IN (1, 2)
        ORDER BY modified_time ASC, path ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByDateAsc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND is_directory = 0
        AND media_kind IN (1, 2)
        ORDER BY modified_time DESC, path DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByDateDesc(sourceType: String, sourceKey: String, limit: Int, offset: Int): List<CachedItem>

    // --- Version-pinned paged queries (read a single committed sync_version) ---

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind = 1
        ORDER BY name COLLATE NOCASE ASC, path ASC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByNameAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind = 1
        ORDER BY name COLLATE NOCASE DESC, path DESC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByNameDescVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind = 1
        ORDER BY modified_time ASC, path ASC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByDateAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind = 1
        ORDER BY modified_time DESC, path DESC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByDateDescVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    /**
     * Insertion-order (rowid) paged read of ONE version. Used while that version is
     * still being written by a first sync: rows only ever APPEND in id order, so
     * already-served OFFSET windows never shift — unlike name/date order, where a
     * later batch can insert rows before an already-read position.
     */
    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind = 1
        ORDER BY id ASC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getImagesPagedByIdAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind IN (1, 2)
        ORDER BY id ASC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByIdAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind IN (1, 2)
        ORDER BY name COLLATE NOCASE ASC, path ASC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByNameAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind IN (1, 2)
        ORDER BY name COLLATE NOCASE DESC, path DESC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByNameDescVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind IN (1, 2)
        ORDER BY modified_time ASC, path ASC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByDateAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind IN (1, 2)
        ORDER BY modified_time DESC, path DESC LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByDateDescVersion(sourceType: String, sourceKey: String, syncVersion: Long, limit: Int, offset: Int): List<CachedItem>

    // Shuffle the entire generation before applying LIMIT and OFFSET. The same
    // (rank, path) pair is used for locating an anchor across page boundaries.
    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND (:snapshotMaxId IS NULL OR id <= :snapshotMaxId)
        ORDER BY ((shuffle_key * :multiplier) & 2147483647), path
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getMediaPagedByShuffleVersion(
        sourceType: String,
        sourceKey: String,
        syncVersion: Long,
        maxMediaKind: Int,
        multiplier: Long,
        limit: Int,
        offset: Int,
        snapshotMaxId: Long?,
    ): List<CachedItem>

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND (:snapshotMaxId IS NULL OR id <= :snapshotMaxId)
        AND (((shuffle_key * :multiplier) & 2147483647), path)
            < (((:shuffleKey * :multiplier) & 2147483647), :path)
        """
    )
    suspend fun countMediaBeforeShuffleVersion(
        sourceType: String,
        sourceKey: String,
        syncVersion: Long,
        maxMediaKind: Int,
        multiplier: Long,
        shuffleKey: Int,
        path: String,
        snapshotMaxId: Long?,
    ): Int

    // Find the next surviving media path in the OLD order. Rows after the
    // removed anchor sort first, then rows before it for wraparound. Comparing
    // the path as well as the rank preserves ties in all five playback orders.
    // The caller looks up just this path in the new order, even for a long gap.
    @Query(
        """
        WITH old_order AS (
            SELECT path, CASE
                WHEN :multiplier IS NOT NULL THEN ((shuffle_key * :multiplier) & 2147483647)
                WHEN :byDate THEN modified_time
                ELSE name
            END AS sort_value
            FROM cached_items
            WHERE source_type = :sourceType AND source_key = :sourceKey AND sync_version = :oldVersion
              AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        )
        SELECT prior.path
        FROM old_order AS anchor
        JOIN cached_items AS live ON live.source_type = :sourceType AND live.source_key = :sourceKey
            AND live.sync_version = :newVersion AND live.is_directory = 0
            AND live.media_kind BETWEEN 1 AND :maxMediaKind
        JOIN old_order AS prior ON prior.path = live.path
        WHERE anchor.path = :path
        ORDER BY
            CASE WHEN :descending
                THEN (prior.sort_value COLLATE NOCASE, prior.path) > (anchor.sort_value, anchor.path)
                ELSE (prior.sort_value COLLATE NOCASE, prior.path) < (anchor.sort_value, anchor.path)
            END,
            CASE WHEN :descending THEN prior.sort_value END COLLATE NOCASE DESC,
            CASE WHEN :descending THEN prior.path END DESC,
            prior.sort_value COLLATE NOCASE, prior.path
        LIMIT 1
        """
    )
    suspend fun nextSurvivingMediaPath(
        sourceType: String,
        sourceKey: String,
        oldVersion: Long,
        newVersion: Long,
        maxMediaKind: Int,
        path: String,
        byDate: Boolean,
        descending: Boolean,
        multiplier: Long?,
    ): String?

    // --- Stable-key ordinal lookup (re-anchor after a refresh) ---
    // A pager that must keep showing the SAME media across a refresh resolves the
    // item's NEW index by counting the rows that sort before it under the
    // session's ordering. The media filter is parameterized as
    // `media_kind BETWEEN 1 AND :maxMediaKind` (1 = images only, 2 = images+videos)
    // so each ordering needs only one query.

    @Query(
        """
        SELECT * FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion AND path = :path
        LIMIT 1
        """
    )
    suspend fun getByPathVersion(sourceType: String, sourceKey: String, syncVersion: Long, path: String): CachedItem?

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND id < :id
        """
    )
    suspend fun countMediaBeforeIdVersion(sourceType: String, sourceKey: String, syncVersion: Long, maxMediaKind: Int, id: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND (name COLLATE NOCASE < :name OR (name COLLATE NOCASE = :name AND path < :path))
        """
    )
    suspend fun countMediaBeforeNameAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, maxMediaKind: Int, name: String, path: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND (name COLLATE NOCASE > :name OR (name COLLATE NOCASE = :name AND path > :path))
        """
    )
    suspend fun countMediaBeforeNameDescVersion(sourceType: String, sourceKey: String, syncVersion: Long, maxMediaKind: Int, name: String, path: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND (modified_time < :modifiedTime OR (modified_time = :modifiedTime AND path < :path))
        """
    )
    suspend fun countMediaBeforeDateAscVersion(sourceType: String, sourceKey: String, syncVersion: Long, maxMediaKind: Int, modifiedTime: Long, path: String): Int

    @Query(
        """
        SELECT COUNT(*) FROM cached_items
        WHERE source_type = :sourceType AND source_key = :sourceKey
        AND sync_version = :syncVersion
        AND is_directory = 0 AND media_kind BETWEEN 1 AND :maxMediaKind
        AND (modified_time > :modifiedTime OR (modified_time = :modifiedTime AND path > :path))
        """
    )
    suspend fun countMediaBeforeDateDescVersion(sourceType: String, sourceKey: String, syncVersion: Long, maxMediaKind: Int, modifiedTime: Long, path: String): Int
}
