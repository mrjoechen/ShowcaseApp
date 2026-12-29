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
                onBatch(listOf(NetworkFile(remoteApi, "/album/$name", name, false, 1, "image/jpeg", "1")))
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
        repository = listing(list),
    )

    private suspend fun metadata() = assertNotNull(db.cacheMetadataDao().getBySource(type, key))
    private suspend fun names() = db.cachedItemDao().getBySource(type, key).map { it.name }.sorted()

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
