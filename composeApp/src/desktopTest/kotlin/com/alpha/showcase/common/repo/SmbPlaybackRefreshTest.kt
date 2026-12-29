package com.alpha.showcase.common.repo

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.alpha.showcase.common.cache.CacheSyncStatus
import com.alpha.showcase.common.cache.NetworkFileCacheService
import com.alpha.showcase.common.cache.SourceCacheDatabase
import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.ui.play.PlayViewModel
import com.alpha.showcase.common.ui.play.PlaybackSlots
import com.alpha.showcase.common.ui.settings.SortRule
import com.alpha.showcase.common.ui.vm.UiState
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class SmbPlaybackRefreshTest {
    private val source = Smb(host = "nas", user = "guest", passwd = "", name = "test", path = "/media")
    private val db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.Default)
        .build()
    private val cache = NetworkFileCacheService(db)
    private var connections = 0
    private val manager = RepoManager(cacheService = cache, smbSourceRepoProvider = {
        connections++
        Listing()
    })
    private val folder = SmbDirectoryEntry("child", true, 0, 0)
    private fun photo(name: String) = SmbDirectoryEntry(name, false, 10, 0)
    @Volatile private var root = listOf(photo("a.jpg"), folder)
    @Volatile private var disconnected = false
    @Volatile private var failChild = false

    @AfterTest fun close() = runBlocking {
        cache.shutdownBackgroundRefreshes()
        db.close()
    }

    @Test fun partialAndDisconnectedRefreshesDoNotChangePlaybackUntilSuccess() = runBlocking {
        val info = checkNotNull(manager.ensureCacheReady(source, true).getOrThrow())
        info.syncCompletion.await()
        val version = checkNotNull(manager.resolveCommittedSyncVersion(info))
        val result = PlayViewModel(manager).getPagedImageFileInfo(
            source, recursive = true, sortRule = SortRule.NameAsc.value, coroutineScope = this,
        )
        val data = (result as UiState.Content).data
        val page = data.loadedPages().getValue(0)
        val slots = PlaybackSlots(data, 1)
        slots.index = 1
        assertEquals("b.jpg", (slots.items.single() as NetworkFile).fileName)
        root = List(205) { photo("incomplete-$it.jpg") } + folder
        failChild = true
        for (offline in listOf(false, true)) {
            disconnected = offline
            data.refreshSource()
            assertIs<CacheSyncStatus.Failed>(cache.syncStatus.replayCache.single())
            assertEquals(version, manager.resolveCommittedSyncVersion(info))
            assertEquals(2, db.cachedItemDao().countBySource(info.sourceType, info.sourceKey))
            assertEquals(0, data.generation)
            assertSame(page, data.loadedPages().getValue(0))
            slots.reconcile()
            assertSame(page[1], slots.items.single())
        }
        slots.advance()
        assertSame(page[0], slots.items.single())
        disconnected = false
        failChild = false
        root = listOf(folder, photo("c.jpg"))
        data.refreshSource()
        withTimeout(5_000) { while (data.generation == 0) delay(5) }
        slots.reconcile()
        assertSame(page[1], slots.items.single())
        slots.advance()
        assertEquals("c.jpg", (slots.items.single() as NetworkFile).fileName)
        assertEquals(1, data.generation)
    }

    @Test fun failedScanCannotReplaceAnExplicitlyEmptyFolderWithPartialRows() = runBlocking {
        root = emptyList()
        val info = checkNotNull(manager.ensureCacheReady(source, true).getOrThrow())
        info.syncCompletion.await()
        val emptyVersion = checkNotNull(manager.resolveCommittedSyncVersion(info))
        root = List(205) { photo("incomplete-$it.jpg") } + folder
        failChild = true
        manager.ensureCacheReady(source, true, forceRefresh = true).getOrNull()?.syncCompletion?.await()
        assertEquals(emptyVersion, manager.resolveCommittedSyncVersion(info))
        assertEquals(0, db.cachedItemDao().countBySource(info.sourceType, info.sourceKey))
    }

    @Test fun directoryRequestsDoNotShareSessionHandlesBetweenSources() = runBlocking {
        manager.getFileDirItems(source, source.path).getOrThrow()
        manager.getFileDirItems(source.copy(host = "other-nas"), source.path).getOrThrow()
        assertEquals(2, connections)
    }

    private inner class Listing : SmbSourceRepo {
        override suspend fun streamItems(
            remoteApi: Smb, recursive: Boolean, filter: ((NetworkFile) -> Boolean)?,
            batchSize: Int, onBatch: suspend (List<NetworkFile>) -> Unit,
        ): Result<Long> = try {
            if (disconnected) throw IOException("Network unreachable")
            Result.success(streamSmbDirectory(remoteApi, "media", "", recursive, filter, batchSize, onBatch) { path ->
                when {
                    path.isEmpty() -> root
                    failChild -> throw IOException("Connection reset during listing")
                    else -> listOf(photo("b.jpg"))
                }
            })
        } catch (failure: IOException) {
            Result.failure(failure)
        }

        override suspend fun getFileDirItems(remoteApi: Smb) = Result.success(emptyList<NetworkFile>())
        override suspend fun getItem(remoteApi: Smb): Result<NetworkFile> = error("Unexpected single file read")
        override suspend fun getItems(remoteApi: Smb, recursive: Boolean, filter: ((NetworkFile) -> Boolean)?):
            Result<List<NetworkFile>> = error("Unexpected unpaged read")
    }
}
