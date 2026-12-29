package com.alpha.showcase.common.cache

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.alpha.showcase.common.cache.entity.CacheMetadata
import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.repo.BatchSourceRepository
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Separate Room connections and refresh registries, as in two desktop processes. */
class NetworkFileCacheServiceSharedDatabaseTest {
    private val file = File.createTempFile("source-cache-shared", ".db")
    private fun open() = Room.databaseBuilder<SourceCacheDatabase>(name = file.absolutePath)
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.Default)
        .build()

    private val db = open()
    private val otherDb = open()
    private val first = NetworkFileCacheService(db)
    private val second = NetworkFileCacheService(otherDb)
    private val source = Smb(host = "nas", user = "guest", passwd = "", name = "album", path = "/album")
    private val type = first.resolveSourceType(source)
    private val key = first.resolveSourceKey(source, recursive = true)

    @AfterTest
    fun close() = runBlocking {
        first.shutdownBackgroundRefreshes()
        second.shutdownBackgroundRefreshes()
        db.close()
        otherDb.close()
        listOf("", "-shm", "-wal", "-journal").forEach { File(file.path + it).delete() }
    }

    private fun listing(
        extra: (String) -> Map<String, String>? = { null },
        list: suspend (emit: suspend (String) -> Unit) -> Unit,
    ) = object : BatchSourceRepository<Smb, NetworkFile> {
        override suspend fun streamItems(
            remoteApi: Smb,
            recursive: Boolean,
            filter: ((NetworkFile) -> Boolean)?,
            batchSize: Int,
            onBatch: suspend (List<NetworkFile>) -> Unit,
        ): Result<Long> {
            var count = 0L
            list { name ->
                onBatch(listOf(NetworkFile(
                    remoteApi, "/album/$name", name, false, 1, "image/jpeg", "1", extra = extra(name),
                )))
                count++
            }
            return Result.success(count)
        }
    }

    private suspend fun NetworkFileCacheService.scan(
        remote: Smb = source,
        list: suspend (emit: suspend (String) -> Unit) -> Unit,
    ): Result<List<NetworkFile>> = getOrLoad(
        remoteApi = remote,
        recursive = true,
        filter = null,
        forceRefresh = true,
        repository = listing(list = list),
    )

    private suspend fun metadata() = assertNotNull(db.cacheMetadataDao().getBySource(type, key))
    private suspend fun names() = db.cachedItemDao().getBySource(type, key).map { it.name }.sorted()

    @Test
    fun repeatedIdenticalDirectoryScansKeepTheSameRowsAndDoNotEvictTheGraceVersion() = runBlocking {
        first.scan { it("grace.jpg") }.getOrThrow()
        first.scan { emit -> emit("a.jpg"); emit("b.jpg") }.getOrThrow()
        val before = db.cachedItemDao().getBySource(type, key)
        val initial = metadata()
        repeat(3) {
            val ready = second.ensureCacheReady(
                source, true, listing { emit -> emit("a.jpg"); emit("b.jpg") }, forceRefresh = true,
            ).getOrThrow()
            assertEquals(2, assertIs<CacheSyncResult.Completed>(ready.completion.await()).totalItems)
            assertEquals(initial.committedSyncVersion, ready.committedSyncVersion)
            assertEquals(initial.committedSyncVersion, metadata().committedSyncVersion)
            assertTrue(metadata().lastReservedSyncVersion > initial.lastReservedSyncVersion)
            assertEquals(before, db.cachedItemDao().getBySource(type, key))
        }
    }

    @Test
    fun forcedJoinerReadsCommittedRowsWhileIdenticalScanIsSuspended() = runBlocking {
        withTimeout(15_000) {
            val files = List(50) { "$it.jpg" }
            first.scan { emit -> files.forEach { emit(it) } }.getOrThrow()
            val before = metadata()
            val paused = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val owner = first.ensureCacheReady(source, true, listing { emit ->
                emit(files.first())
                paused.complete(Unit)
                resume.await()
                files.drop(1).forEach { emit(it) }
            }, forceRefresh = true).getOrThrow()
            try {
                paused.await()
                val joined = first.ensureCacheReady(
                    source, true, listing { error("Duplicate scan") }, forceRefresh = true,
                ).getOrThrow()
                assertSame(owner.completion, joined.completion)
                assertEquals(before.committedSyncVersion, joined.committedSyncVersion)
                assertEquals(files.size, second.countMedia(type, key, false, joined.committedSyncVersion))
                assertEquals(files.size, db.cachedItemDao().countBySource(type, key))
            } finally {
                resume.complete(Unit)
            }
            assertIs<CacheSyncResult.Completed>(owner.completion.await())
            assertEquals(before.committedSyncVersion, metadata().committedSyncVersion)
        }
    }

    @Test
    fun cacheHitsAndChangedScansLeaveOldRowsUntouched() = runBlocking {
        first.scan { it("base.jpg") }.getOrThrow()
        val dao = db.cachedItemDao()
        val row = dao.getBySource(type, key).single().copy(lastAccessed = 1)
        dao.deleteBySource(type, key)
        dao.insertOrIgnore(listOf(row))
        first.ensureCacheReady(source, true, listing { error("Expected a cache hit") }).getOrThrow()
        assertEquals(row, dao.getBySource(type, key).single())
        second.scan { it("new.jpg") }.getOrThrow()
        assertEquals(row, dao.getBySourceVersion(type, key, row.syncVersion).single())
    }

    @Test
    fun metadataOnlyEditAfterAnIdenticalBatchStillPublishesTheWholeDirectory() = runBlocking {
        val files = listOf("a.jpg", "b.jpg", "c.jpg")
        first.scan { emit -> files.forEach { emit(it) } }.getOrThrow()
        val previous = metadata().committedSyncVersion
        val repository = listing(extra = { name ->
            if (name == "b.jpg") mapOf("etag" to "new") else null
        }) { emit -> files.forEach { emit(it) } }
        val ready = second.ensureCacheReady(source, true, repository, forceRefresh = true).getOrThrow()
        assertEquals(3, assertIs<CacheSyncResult.Completed>(ready.completion.await()).totalItems)
        val current = metadata().committedSyncVersion
        assertTrue(current > previous)
        assertEquals(files, db.cachedItemDao().getBySourceVersion(type, key, current).map { it.name })
        assertEquals(MediaDiff(modified = setOf("/album/b.jpg")), first.mediaDiff(type, key, previous, current, false))
    }

    @Test
    fun aSupersededPrefixCannotCommitOrCopyOverANewerListing() = runBlocking {
        withTimeout(15_000) {
            first.scan { emit -> emit("a.jpg"); emit("b.jpg") }.getOrThrow()
            val matched = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    emit("a.jpg")
                    matched.complete(Unit)
                    resume.await()
                    emit("late.jpg")
                }
            }
            matched.await()
            second.scan { emit -> emit("a.jpg"); emit("new.jpg") }.getOrThrow()
            val committed = metadata()
            resume.complete(Unit)
            assertEquals(listOf("a.jpg", "new.jpg"), older.await().getOrThrow().map { it.fileName })
            assertEquals(committed, metadata())
            assertEquals(listOf("a.jpg", "a.jpg", "b.jpg", "new.jpg"), names())
        }
    }

    @Test
    fun aFailedScanAfterMatchingSeveralBatchesDoesNotPublishThePrefix() = runBlocking {
        first.scan { emit -> emit("a.jpg"); emit("b.jpg"); emit("c.jpg") }.getOrThrow()
        val previous = metadata()
        val before = db.cachedItemDao().getBySource(type, key)
        val result = second.ensureCacheReady(
            source, true, listing { emit ->
                emit("a.jpg")
                emit("b.jpg")
                error("unreadable subdirectory")
            }, forceRefresh = true,
        ).getOrThrow()
        assertIs<CacheSyncResult.Failed>(result.completion.await())
        assertEquals(previous.committedSyncVersion, result.committedSyncVersion)
        assertEquals(before, db.cachedItemDao().getBySource(type, key))
    }

    @Test
    fun matchingPrefixHandlesAppendsTailDeletionAndDuplicatePaths() = runBlocking {
        first.scan { emit -> emit("a.jpg"); emit("b.jpg") }.getOrThrow()
        suspend fun checkListing(input: List<String>) {
            val expected = input.distinct()
            val files = first.scan { emit -> input.forEach { emit(it) } }.getOrThrow()
            assertEquals(expected, files.map { it.fileName })
            val latest = metadata()
            assertEquals(expected.size, latest.totalItems)
            assertEquals(expected.sorted(), db.cachedItemDao()
                .getBySourceVersion(type, key, latest.committedSyncVersion).map { it.name })
        }
        checkListing(listOf("a.jpg", "b.jpg", "c.jpg"))
        checkListing(listOf("a.jpg", "b.jpg"))
        checkListing(listOf("a.jpg", "a.jpg", "b.jpg", "d.jpg"))
        checkListing(emptyList())
    }

    @Test
    fun aStaleMigratedCountCannotHideATailDeletion() = runBlocking {
        first.scan { emit -> emit("a.jpg"); emit("b.jpg") }.getOrThrow()
        val before = metadata()
        // The v3 migration merged rows from interrupted scans without recounting them.
        db.cacheMetadataDao().insertOrReplace(before.copy(totalItems = 1))

        second.scan { it("a.jpg") }.getOrThrow()
        val current = metadata()
        assertEquals(1, current.totalItems)
        val files = db.cachedItemDao().getBySourceVersion(type, key, current.committedSyncVersion)
        assertEquals(listOf("a.jpg"), files.map { it.name })
        assertEquals(
            MediaDiff(removed = setOf("/album/b.jpg")),
            first.mediaDiff(type, key, before.committedSyncVersion, current.committedSyncVersion, false),
        )
    }

    @Test
    fun interruptedBatchesArePurgedEvenIfTheNextDirectoryReadFails() = runBlocking {
        first.scan { it("grace.jpg") }.getOrThrow()
        first.scan { it("current.jpg") }.getOrThrow()
        val current = metadata()
        val dao = db.cachedItemDao()
        val row = dao.getBySourceVersion(type, key, current.committedSyncVersion).single()
        val abandoned = current.committedSyncVersion + 100
        dao.insertOrIgnore(List(3) { row.copy(id = 0, syncVersion = abandoned + it) })
        db.cacheMetadataDao().insertOrReplace(current.copy(
            status = CacheMetadata.STATUS_UPDATING,
            lastReservedSyncVersion = abandoned + 2,
        ))
        val other = source.copy(host = "other-nas")
        first.scan(other) { it("other.jpg") }.getOrThrow()
        val fallback = second.scan { emit ->
            emit("partial.jpg")
            error("unreadable subdirectory")
        }
        assertEquals(listOf("current.jpg"), fallback.getOrThrow().map { it.fileName })
        assertTrue(metadata().lastReservedSyncVersion > abandoned + 2)
        assertEquals(listOf("current.jpg", "grace.jpg"), names())
        assertEquals("other.jpg", dao.getBySource(type, first.resolveSourceKey(other, true)).single().name)
    }

    @Test
    fun lateSuccessCannotReplaceNewerCommit() = finishAfterNewerCommit(fail = false)

    @Test
    fun lateFailureCannotRollBackNewerCommit() = finishAfterNewerCommit(fail = true)

    @Test
    fun supersededPagedRefreshCanStillPinTheNewCommittedListing() = runBlocking {
        withTimeout(15_000) {
            first.scan { it("base.jpg") }.getOrThrow()
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.ensureCacheReady(
                    remoteApi = source, recursive = true, supportVideo = false, forceRefresh = true,
                    repository = listing { emit ->
                        started.complete(Unit)
                        resume.await()
                        emit("late.jpg")
                    },
                ).getOrThrow()
            }
            started.await()
            second.scan { it("latest.jpg") }.getOrThrow()
            val committed = metadata()
            resume.complete(Unit)
            val ready = older.await()
            assertIs<CacheSyncResult.Failed>(ready.completion.await())
            assertEquals(committed.committedSyncVersion, ready.committedSyncVersion)
            assertEquals(committed, metadata())
        }
    }

    @Test
    fun firstLoadWaitsForTheOtherProcessToCommit() = firstLoadTakenOver(preview = false)

    @Test
    fun firstPreviewDoesNotSettleWhileTheWinnerIsStillScanning() = firstLoadTakenOver(preview = true)

    private fun firstLoadTakenOver(preview: Boolean) = runBlocking {
        withTimeout(15_000) {
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val lostReservation = CompletableDeferred<Unit>()
            val older = async {
                first.ensureCacheReady(source, recursive = true, repository = listing { emit ->
                    if (preview) repeat(50) { emit("preview-$it.jpg") }
                    started.complete(Unit)
                    resume.await()
                    try {
                        emit("late.jpg")
                    } finally {
                        lostReservation.complete(Unit)
                    }
                })
            }
            started.await()
            val snapshot = if (preview) older.await().getOrThrow() else null
            if (snapshot != null) assertTrue(snapshot.initialSnapshot)

            second.scan { emit ->
                emit("winner.jpg")
                resume.complete(Unit)
                lostReservation.await()
                if (snapshot != null) {
                    assertEquals(50, first.countMedia(type, key, false, snapshot.committedSyncVersion))
                }
                // Neither the initial load nor an already-visible preview should
                // report terminal failure while no committed version exists.
                assertNull(withTimeoutOrNull(1_000) {
                    if (snapshot == null) older.await() else snapshot.completion.await()
                    true
                })
                emit("last.jpg")
            }.getOrThrow()

            val ready = older.await().getOrThrow()
            assertIs<CacheSyncResult.Failed>(ready.completion.await())
            val committed = metadata().committedSyncVersion
            if (!preview) assertEquals(committed, ready.committedSyncVersion)
            assertEquals(committed, first.resolveCommittedSyncVersion(type, key))
            assertEquals(listOf("last.jpg", "winner.jpg"), names())
        }
    }

    @Test
    fun deletingTheSourceDoesNotWaitForAnotherProcessToFinish() = runBlocking {
        withTimeout(15_000) {
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    started.complete(Unit)
                    resume.await()
                    emit("late.jpg")
                }
            }
            started.await()
            second.scan { emit ->
                emit("new.jpg")
                resume.complete(Unit)
                withTimeout(3_000) { first.deleteSource(source) }
                assertTrue(older.await().isFailure)
            }
            assertNull(db.cacheMetadataDao().getBySource(type, key))
            assertTrue(names().isEmpty())
        }
    }

    @Test
    fun extremeVersionOnOneSourceCannotExhaustAnotherSource() = runBlocking {
        withTimeout(15_000) {
            first.scan { it("base.jpg") }.getOrThrow()
            db.cacheMetadataDao().insertOrReplace(metadata().copy(committedSyncVersion = Long.MAX_VALUE - 1))
            first.scan { it("limit.jpg") }.getOrThrow()
            assertEquals(Long.MAX_VALUE, metadata().committedSyncVersion)
            val other = source.copy(host = "other-nas")
            first.scan(other) { it("other.jpg") }.getOrThrow()
            val otherKey = first.resolveSourceKey(other, recursive = true)
            assertEquals(listOf("other.jpg"), db.cachedItemDao().getBySource(type, otherKey).map { it.name })
            assertEquals(Long.MAX_VALUE, metadata().committedSyncVersion)
        }
    }

    private fun finishAfterNewerCommit(fail: Boolean) = runBlocking {
        withTimeout(15_000) {
            first.scan { it("base.jpg") }.getOrThrow()
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    emit("old.jpg")
                    started.complete(Unit)
                    resume.await()
                    if (fail) error("late listing failure")
                }
            }
            started.await()
            second.scan { it("latest.jpg") }.getOrThrow()
            val committed = metadata()
            resume.complete(Unit)
            val result = older.await()
            assertEquals(committed, metadata())
            assertEquals(listOf("base.jpg", "latest.jpg"), names())
            assertEquals(listOf("latest.jpg"), result.getOrThrow().map { it.fileName })
        }
    }

    @Test
    fun olderCompletionDoesNotDeleteNewerUnfinishedBatches() = runBlocking {
        withTimeout(15_000) {
            first.scan { it("base.jpg") }.getOrThrow()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    emit("old.jpg")
                    started.complete(Unit)
                    finish.await()
                }
            }
            started.await()
            second.scan { emit ->
                emit("one.jpg")
                val updating = metadata()
                finish.complete(Unit)
                older.await()
                assertEquals(updating, metadata())
                emit("two.jpg")
            }.getOrThrow()
            assertEquals(listOf("base.jpg", "one.jpg", "two.jpg"), names())
            assertEquals(2, metadata().totalItems)
        }
    }

    @Test
    fun generationIsReservedBeforeFirstBatchEvenWithClockRollback() = runBlocking {
        withTimeout(15_000) {
            // Both independent clocks are behind the same metadata-only generation.
            val floor = 4_100_000_000_000L
            db.cacheMetadataDao().insertOrReplace(
                CacheMetadata(
                    sourceType = type, sourceKey = key, lastUpdated = 1, nextUpdateTime = 1,
                    totalItems = 0, updateStrategy = CacheMetadata.STRATEGY_STALE_WHILE_REVALIDATE,
                    isRecursive = true, committedSyncVersion = floor,
                )
            )
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    started.complete(Unit)
                    resume.await()
                    emit("late.jpg")
                }
            }
            started.await()
            second.scan { it("latest.jpg") }.getOrThrow()
            val committed = metadata()
            resume.complete(Unit)
            older.await()
            assertTrue(committed.committedSyncVersion > floor + 1)
            assertEquals(committed, metadata())
            assertEquals(listOf("latest.jpg"), names())
        }
    }

    @Test
    fun recreatedSourceIsIsolatedEvenWhenItReusesTheSameGeneration() = runBlocking {
        withTimeout(15_000) {
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    started.complete(Unit)
                    resume.await()
                    emit("late.jpg")
                }
            }
            started.await()
            val original = metadata()
            second.deleteSource(source)
            // Simulate a re-added source whose first scan got the same timestamp.
            val id = db.cacheMetadataDao().insertOrReplace(original.copy(id = 0))
            assertTrue(id != original.id)
            resume.complete(Unit)
            older.await()
            assertEquals(original.copy(id = id), metadata())
            assertTrue(names().isEmpty())
        }
    }

    @Test
    fun deletionInOtherProcessCannotBeUndoneByLateBatch() = runBlocking {
        withTimeout(15_000) {
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val older = async {
                first.scan { emit ->
                    started.complete(Unit)
                    resume.await()
                    emit("late.jpg")
                }
            }
            started.await()
            second.deleteSource(source)
            resume.complete(Unit)
            older.await()
            assertNull(db.cacheMetadataDao().getBySource(type, key))
            assertTrue(names().isEmpty())
        }
    }
}
