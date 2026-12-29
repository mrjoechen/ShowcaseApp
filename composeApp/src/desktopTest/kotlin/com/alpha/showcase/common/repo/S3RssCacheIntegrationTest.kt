package com.alpha.showcase.common.repo

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.alpha.showcase.api.s3.S3ListPage
import com.alpha.showcase.api.s3.S3ObjectItem
import com.alpha.showcase.common.cache.CacheSyncResult
import com.alpha.showcase.common.cache.MediaDiff
import com.alpha.showcase.common.cache.NetworkFileCacheService
import com.alpha.showcase.common.cache.SourceCacheDatabase
import com.alpha.showcase.common.networkfile.storage.remote.RssSource
import com.alpha.showcase.common.networkfile.storage.remote.S3Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class S3RssCacheIntegrationTest {

    private lateinit var database: SourceCacheDatabase
    private lateinit var cacheService: NetworkFileCacheService

    @BeforeTest
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.Default)
            .build()
        cacheService = NetworkFileCacheService(database)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        cacheService.shutdownBackgroundRefreshes()
        database.close()
    }

    @Test
    fun s3UsesCacheBackedPagingInsteadOfLegacyFullListLoading() = runBlocking {
        val source = S3Source(
            name = "Archive",
            endpoint = "s3.amazonaws.com",
            accessKey = "access",
            secretKey = "encrypted-secret",
            bucket = "photos",
        )
        val s3Repo = S3SourceRepo { _, _, _ ->
            S3ListPage(
                objects = listOf(
                    S3ObjectItem(
                        key = "album/cat.jpg",
                        size = 10,
                        lastModified = "2026-08-20T01:02:03Z",
                        etag = "cat-v1",
                    ),
                ),
                commonPrefixes = emptyList(),
                isTruncated = false,
                nextContinuationToken = null,
            )
        }
        val manager = RepoManager(
            s3SourceRepo = s3Repo,
            cacheService = cacheService,
        )

        val info = assertNotNull(manager.ensureCacheReady(source, recursive = true).getOrThrow())
        info.syncCompletion.await()

        assertEquals(1, manager.countMedia(info, supportVideo = false))
        val file = manager.loadMediaPage(info, supportVideo = false, sortRule = 1, offset = 0, limit = 10).single()
        assertEquals("album/cat.jpg", file.path)
        assertIs<S3Source>(file.remote)
        assertEquals("album/cat.jpg", file.extra?.get(S3_OBJECT_KEY))
        assertEquals(
            "cat-v1",
            file.extra?.get("etag"),
            "the DB round-trip must retain the object version used by Coil's cache key",
        )
    }

    @Test
    fun forcedRefreshComparesOnlyPlayablePathsEvenWhenCountIsUnchanged() = runBlocking {
        val source = S3Source(
            name = "Photos",
            endpoint = "s3.amazonaws.com",
            accessKey = "access",
            secretKey = "secret",
            bucket = "photos",
        )
        fun image(key: String) = S3ObjectItem(key, size = 10, lastModified = "100", etag = "v1")
        var items = listOf(
            image("same.jpg"), image("removed.jpg"), image("size.jpg"),
            image("time.jpg"), image("etag.jpg"), image("ignore.txt"),
        )
        val manager = RepoManager(
            s3SourceRepo = S3SourceRepo { _, _, _ ->
                S3ListPage(items, emptyList(), isTruncated = false, nextContinuationToken = null)
            },
            cacheService = cacheService,
        )
        val original = assertNotNull(manager.ensureCacheReady(source, recursive = true).getOrThrow())
        assertIs<CacheSyncResult.Completed>(original.syncCompletion.await())

        items = listOf(
            image("added.jpg"), image("same.jpg"), image("size.jpg").copy(size = 12),
            image("time.jpg").copy(lastModified = "110"), image("etag.jpg").copy(etag = "v2"),
            image("clip.mp4"), image("folder/"),
        )
        val refreshed = assertNotNull(
            manager.ensureCacheReady(source, recursive = true, forceRefresh = true).getOrThrow(),
        )
        assertEquals(7, assertIs<CacheSyncResult.Completed>(refreshed.syncCompletion.await()).totalItems)
        val newVersion = assertNotNull(manager.resolveCommittedSyncVersion(original))
        val expected = MediaDiff(
            added = setOf("added.jpg"),
            removed = setOf("removed.jpg"),
            modified = setOf("size.jpg", "time.jpg", "etag.jpg"),
        )
        assertEquals(expected, manager.mediaDiff(original, newVersion, supportVideo = false))
        assertEquals(
            expected.copy(added = expected.added + "clip.mp4"),
            manager.mediaDiff(original, newVersion, supportVideo = true),
        )
    }

    @Test
    fun reorderedRowsWithNewSyncTimestampsLeaveThePlayableSetUnchanged() = runBlocking {
        val source = RssSource(name = "News", url = "https://example.com/feed.xml")
        var urls = listOf("https://cdn.example.com/a.jpg", "https://cdn.example.com/b.jpg")
        val manager = RepoManager(rssSourceRepo = RssSourceRepo { urls }, cacheService = cacheService)
        val original = assertNotNull(manager.ensureCacheReady(source, recursive = false).getOrThrow())
        assertIs<CacheSyncResult.Completed>(original.syncCompletion.await())
        urls = urls.reversed()
        val refreshed = assertNotNull(
            manager.ensureCacheReady(source, recursive = false, forceRefresh = true).getOrThrow(),
        )
        assertIs<CacheSyncResult.Completed>(refreshed.syncCompletion.await())
        val version = assertNotNull(manager.resolveCommittedSyncVersion(original))
        assertTrue(version > assertNotNull(original.committedSyncVersion))
        assertTrue(manager.mediaDiff(original, version, supportVideo = false).isEmpty)
    }

    @Test
    fun rssUsesConfiguredRefreshIntervalForItsCacheTtl() = runBlocking {
        val refreshInterval = 123_456L
        val source = RssSource(
            name = "News",
            url = "https://example.com/feed.xml",
            refreshInterval = refreshInterval,
        )
        val manager = RepoManager(
            rssSourceRepo = RssSourceRepo {
                listOf("https://cdn.example.com/hero.jpg")
            },
            cacheService = cacheService,
        )

        val info = assertNotNull(manager.ensureCacheReady(source, recursive = false).getOrThrow())
        info.syncCompletion.await()
        val metadata = assertNotNull(
            database.cacheMetadataDao().getBySource(info.sourceType, info.sourceKey),
        )

        assertEquals(refreshInterval, metadata.nextUpdateTime - metadata.lastUpdated)
        assertEquals(1, manager.countMedia(info, supportVideo = false))
    }
}
