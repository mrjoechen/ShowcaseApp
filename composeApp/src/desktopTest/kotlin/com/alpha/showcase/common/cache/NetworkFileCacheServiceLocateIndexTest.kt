package com.alpha.showcase.common.cache

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.alpha.showcase.common.cache.entity.CACHED_ITEM_MEDIA_KIND_IMAGE
import com.alpha.showcase.common.cache.entity.CACHED_ITEM_MEDIA_KIND_OTHER
import com.alpha.showcase.common.cache.entity.CACHED_ITEM_MEDIA_KIND_VIDEO
import com.alpha.showcase.common.cache.entity.CachedItem
import com.alpha.showcase.common.networkfile.storage.remote.RssSource
import com.alpha.showcase.common.repo.CachedSourceInfo
import com.alpha.showcase.common.repo.RepoManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * Regression coverage for the stable-key ordinal locator: for EVERY row and
 * EVERY supported ordering, [NetworkFileCacheService.locateMediaIndex] must
 * agree with the position the paged queries would serve that row at — including
 * duplicate names (case-insensitive collation) and duplicate timestamps, where
 * only the path tiebreaker defines the order.
 */
class NetworkFileCacheServiceLocateIndexTest {

    private lateinit var db: SourceCacheDatabase
    private lateinit var service: NetworkFileCacheService

    private val sourceType = "unsplash"
    private val sourceKey = "locate-key"
    private val version = 100L

    @BeforeTest
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.Default)
            .build()
        service = NetworkFileCacheService(db)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        service.shutdownBackgroundRefreshes()
        db.close()
    }

    private fun row(
        name: String,
        path: String,
        modifiedTime: Long,
        mediaKind: Int = CACHED_ITEM_MEDIA_KIND_IMAGE,
        isDirectory: Boolean = false,
    ) = CachedItem(
        sourceType = sourceType,
        sourceKey = sourceKey,
        parentPath = "/",
        name = name,
        path = path,
        isDirectory = isDirectory,
        size = 1,
        mimeType = if (mediaKind == CACHED_ITEM_MEDIA_KIND_VIDEO) "video/mp4" else "image/jpeg",
        mediaKind = mediaKind,
        modifiedTime = modifiedTime,
        syncVersion = version,
    )

    private suspend fun seed() {
        db.cachedItemDao().insertOrIgnore(
            listOf(
                // Duplicate names (case difference exercises COLLATE NOCASE) and
                // duplicate timestamps: only `path` gives them a stable order.
                row(name = "b.jpg", path = "p/1-b.jpg", modifiedTime = 200),
                row(name = "a.jpg", path = "p/2-a.jpg", modifiedTime = 300),
                row(name = "B.jpg", path = "p/3-B.jpg", modifiedTime = 200),
                row(name = "a.jpg", path = "p/4-a.jpg", modifiedTime = 100),
                row(name = "v.mp4", path = "p/5-v.mp4", modifiedTime = 200, mediaKind = CACHED_ITEM_MEDIA_KIND_VIDEO),
                row(name = "dir", path = "p/dir", modifiedTime = 0, mediaKind = CACHED_ITEM_MEDIA_KIND_OTHER, isDirectory = true),
                row(name = "notes.txt", path = "p/notes.txt", modifiedTime = 0, mediaKind = CACHED_ITEM_MEDIA_KIND_OTHER),
            )
        )
    }

    private suspend fun pagedRows(sortRule: Int, supportVideo: Boolean): List<CachedItem> {
        val dao = db.cachedItemDao()
        return if (supportVideo) {
            when (sortRule) {
                2 -> dao.getMediaPagedByNameDescVersion(sourceType, sourceKey, version, 100, 0)
                3 -> dao.getMediaPagedByDateAscVersion(sourceType, sourceKey, version, 100, 0)
                4 -> dao.getMediaPagedByDateDescVersion(sourceType, sourceKey, version, 100, 0)
                else -> dao.getMediaPagedByNameAscVersion(sourceType, sourceKey, version, 100, 0)
            }
        } else {
            when (sortRule) {
                2 -> dao.getImagesPagedByNameDescVersion(sourceType, sourceKey, version, 100, 0)
                3 -> dao.getImagesPagedByDateAscVersion(sourceType, sourceKey, version, 100, 0)
                4 -> dao.getImagesPagedByDateDescVersion(sourceType, sourceKey, version, 100, 0)
                else -> dao.getImagesPagedByNameAscVersion(sourceType, sourceKey, version, 100, 0)
            }
        }
    }

    @Test
    fun randomOrderAndExactIndicesSurvivePageBoundaryChangesAndNewRowIds() = runTest {
        val manager = RepoManager(cacheService = service)
        val source = CachedSourceInfo(
            sourceType, sourceKey, RssSource("news", "https://example.org/rss"),
            CompletableDeferred(CacheSyncResult.AlreadyFresh), committedSyncVersion = version,
        )
        val rows = List(415) { row("$it.jpg", "p/$it.jpg", it.toLong()) }
        val additions = List(50) { row("new$it.jpg", "p/new$it.jpg", it.toLong()) }
        val updated = source.copy(committedSyncVersion = version + 1)
        db.cachedItemDao().insertOrIgnore(rows)
        db.cachedItemDao().insertOrIgnore(
            (additions + rows.drop(1).reversed()).map { it.copy(syncVersion = version + 1) }
        )
        suspend fun paths(info: CachedSourceInfo, seed: Long, pageSize: Int): List<String> =
            (0 until manager.countMedia(info, false) step pageSize).flatMap { offset ->
                manager.loadMediaPage(info, false, 1, offset, pageSize, shuffleSeed = seed).map { it.path }
            }

        val seed = Long.MAX_VALUE
        val before = paths(source, seed, 200)
        assertNotEquals(before, paths(source, 45L, 200))
        val after = paths(updated, seed, 200)
        assertEquals(after, paths(updated, seed, 73))
        assertEquals(before - rows.first().path, after.filterNot { it.startsWith("p/new") })
        assertEquals(464, after.toSet().size)
        for (index in listOf(0, 199, 200, 399, 400, after.lastIndex)) {
            assertEquals(index, manager.locateMediaIndex(updated, false, 4, after[index], shuffleSeed = seed))
        }
        assertEquals(rows.map { it.path }, paths(source.copy(initialSnapshot = true), seed, 200))
    }

    @Test
    fun frozenRandomSnapshotIgnoresAppendsUntilCommitWithoutReorderingExistingRows() = runTest {
        val manager = RepoManager(cacheService = service)
        val snapshot = CachedSourceInfo(
            sourceType, sourceKey, RssSource("news", "https://example.org/rss"),
            CompletableDeferred(CacheSyncResult.AlreadyFresh), committedSyncVersion = version, initialSnapshot = true,
        )
        assertEquals(0L, manager.snapshotMaxId(snapshot))
        seed()
        val bound = manager.snapshotMaxId(snapshot)
        val seed = 7145L
        suspend fun page(info: CachedSourceInfo, offset: Int) =
            manager.loadMediaPage(info, false, 0, offset, 2, seed, bound).map { it.path }

        val before = page(snapshot, 0) + page(snapshot, 2)
        val dao = db.cachedItemDao()
        dao.insertOrIgnore(
            listOf(
                row("new.jpg", "p/new.jpg", 500).copy(shuffleKey = 0),
                row("new.mp4", "p/new.mp4", 500, CACHED_ITEM_MEDIA_KIND_VIDEO),
                row("other.jpg", "p/other.jpg", 500).copy(syncVersion = version + 1),
            )
        )
        assertEquals(4, manager.countMedia(snapshot, false, bound))
        assertEquals(5, manager.countMedia(snapshot, true, bound))
        assertEquals(before, page(snapshot, 0) + page(snapshot, 2))
        assertEquals(emptyList(), page(snapshot, 4))
        assertNull(manager.locateMediaIndex(snapshot, false, 0, "p/new.jpg", seed, bound))
        before.forEachIndexed { index, path ->
            assertEquals(index, manager.locateMediaIndex(snapshot, false, 0, path, seed, bound))
        }

        val committed = snapshot.copy(initialSnapshot = false)
        assertEquals(5, manager.countMedia(committed, false, bound))
        assertEquals(0, manager.locateMediaIndex(committed, false, 0, "p/new.jpg", seed, bound))
        assertEquals(listOf("p/new.jpg") + before, page(committed, 0) + page(committed, 2) + page(committed, 4))
    }

    @Test
    fun randomOrderBreaksKeyTiesByPathAndRespectsMediaFilters() = runTest {
        val image = row("Aa.jpg", "p/Aa.jpg", 10)
        val other = row("BB.jpg", "p/BB.jpg", 10)
        assertEquals(image.path.hashCode(), other.path.hashCode())
        assertNotEquals(image.shuffleKey, other.shuffleKey)
        val video = row("v.mp4", "p/v.mp4", 20, CACHED_ITEM_MEDIA_KIND_VIDEO)
        db.cachedItemDao().insertOrIgnore(listOf(video, other, image).map { it.copy(shuffleKey = 88) })
        for (withVideo in listOf(false, true)) {
            val expected = if (withVideo) listOf(image, other, video) else listOf(image, other)
            val actual = service.loadMediaPage(
                RssSource("news", "https://example.org/rss"), sourceType, sourceKey,
                withVideo, 2, 0, 10, version, shuffleSeed = -10L,
            )
            assertEquals(expected.map { it.path }, actual.map { it.path })
            expected.forEachIndexed { index, item ->
                assertEquals(
                    index,
                    service.locateMediaIndex(sourceType, sourceKey, withVideo, 2, version, false, item.path, -10L),
                )
            }
        }
    }

    @Test
    fun nextSurvivorUsesPreviousOrderAndWrapsAcrossTiesForEverySort() = runTest {
        val source = RssSource("news", "https://example.org/rss")
        val old = List(24) { i ->
            val kind = if (i % 5 == 0) CACHED_ITEM_MEDIA_KIND_VIDEO else CACHED_ITEM_MEDIA_KIND_IMAGE
            row(if (i % 3 == 0) "Photo" else "photo", "p/$i", (i % 4).toLong(), kind)
                .copy(shuffleKey = i % 7)
        }
        val surviving = old.filterIndexed { i, _ -> i % 3 == 1 }.map {
            it.copy(name = "renamed", modifiedTime = 123, syncVersion = version + 1)
        }
        db.cachedItemDao().insertOrIgnore(old + surviving +
            row("added", "p/new", 0).copy(syncVersion = version + 1))
        for (video in listOf(false, true)) {
            for (sort in 0..4) {
                val seed = if (sort == 0) 413L else null
                suspend fun paths(v: Long) = service.loadMediaPage(
                    source, sourceType, sourceKey, video, sort, 0, 100, v, shuffleSeed = seed,
                ).map { it.path }
                val before = paths(version)
                val after = paths(version + 1).toSet()
                for ((i, path) in before.withIndex()) {
                    if (path in after) continue
                    val expected = (before.drop(i + 1) + before.take(i)).first { it in after }
                    assertEquals(
                        expected,
                        service.nextSurvivingMediaPath(sourceType, sourceKey, version, version + 1,
                            video, sort, path, seed),
                        "sort=$sort video=$video removed=$path",
                    )
                }
            }
        }
    }

    @Test
    fun ordinalAgreesWithPagedOrderingForEverySortAndMediaFilter() = runTest {
        seed()
        for (supportVideo in listOf(false, true)) {
            for (sortRule in listOf(1, 2, 3, 4)) {
                val ordered = pagedRows(sortRule, supportVideo)
                ordered.forEachIndexed { expected, item ->
                    assertEquals(
                        expected,
                        service.locateMediaIndex(
                            sourceType, sourceKey, supportVideo, sortRule,
                            syncVersion = version, insertionOrder = false, path = item.path,
                        ),
                        "sortRule=$sortRule supportVideo=$supportVideo path=${item.path}",
                    )
                }
            }
        }
    }

    @Test
    fun ordinalAgreesWithInsertionOrderPaging() = runTest {
        seed()
        val byId = db.cachedItemDao().getMediaPagedByIdAscVersion(sourceType, sourceKey, version, 100, 0)
        byId.forEachIndexed { expected, item ->
            assertEquals(
                expected,
                service.locateMediaIndex(
                    sourceType, sourceKey, supportVideo = true, sortRule = -1,
                    syncVersion = version, insertionOrder = true, path = item.path,
                ),
                "insertion order path=${item.path}",
            )
        }
    }

    @Test
    fun locateReturnsNullForMissingFilteredOrNonMediaPaths() = runTest {
        seed()
        // Unknown path.
        assertNull(service.locateMediaIndex(sourceType, sourceKey, false, 1, version, false, "p/none.jpg"))
        // Wrong version.
        assertNull(service.locateMediaIndex(sourceType, sourceKey, false, 1, version + 1, false, "p/1-b.jpg"))
        // Directory and non-media rows are never locatable.
        assertNull(service.locateMediaIndex(sourceType, sourceKey, true, 1, version, false, "p/dir"))
        assertNull(service.locateMediaIndex(sourceType, sourceKey, true, 1, version, false, "p/notes.txt"))
        // A video is filtered out of an images-only session.
        assertNull(service.locateMediaIndex(sourceType, sourceKey, false, 1, version, false, "p/5-v.mp4"))
    }
}
