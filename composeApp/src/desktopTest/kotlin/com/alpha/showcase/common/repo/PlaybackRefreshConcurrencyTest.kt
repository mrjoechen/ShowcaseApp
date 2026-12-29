package com.alpha.showcase.common.repo

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.alpha.showcase.common.cache.NetworkFileCacheService
import com.alpha.showcase.common.cache.NetworkFileCacheServiceInitialReadTest.RecordingSQLiteDriver
import com.alpha.showcase.common.cache.SourceCacheDatabase
import com.alpha.showcase.common.networkfile.model.NetworkFile
import com.alpha.showcase.common.networkfile.storage.remote.Smb
import com.alpha.showcase.common.ui.play.PagingPlayItems
import com.alpha.showcase.common.ui.play.PlayViewModel
import com.alpha.showcase.common.ui.play.PlaybackSlots
import com.alpha.showcase.common.ui.play.runSourceRefreshLoop
import com.alpha.showcase.common.ui.settings.SortRule
import com.alpha.showcase.common.ui.vm.UiState
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlaybackRefreshConcurrencyTest {
    private val source = Smb(host = "nas", user = "guest", passwd = "", name = "photos", path = "/album")
    private val driver = RecordingSQLiteDriver(BundledSQLiteDriver())
    private val db = Room.inMemoryDatabaseBuilder<SourceCacheDatabase>()
        .setDriver(driver)
        .setQueryCoroutineContext(Dispatchers.Default)
        .build()
    private val cache = NetworkFileCacheService(db)
    private val manager = RepoManager(cacheService = cache, smbSourceRepoProvider = { Listing() })
    private val model = PlayViewModel(manager)
    private val scans = AtomicInteger()
    private val scanning = CompletableDeferred<Unit>()
    private val finish = CompletableDeferred<Unit>()
    private var photos: (Int) -> List<String> = { listOf("$it.jpg") }

    @AfterTest fun close() = runBlocking {
        finish.complete(Unit)
        cache.shutdownBackgroundRefreshes()
        db.close()
    }

    private suspend fun open(scope: CoroutineScope, api: Smb = source) = (model.getPagedImageFileInfo(
        api, recursive = true, sortRule = SortRule.NameAsc.value, coroutineScope = scope,
    ) as UiState.Content).data

    private fun PagingPlayItems.photo() = (this[0] as NetworkFile).fileName

    @Test fun aSingleRemovalInALoadedPageUsesItsPositionAndWrapsWithoutJoiningTheAlbum() = runBlocking {
        photos = { scan ->
            when (scan) {
                0 -> listOf("a.jpg", "b.jpg", "c.jpg", "d.jpg")
                1 -> listOf("a.jpg", "c.jpg", "d.jpg")
                else -> listOf("a.jpg", "c.jpg")
            }
        }
        finish.complete(Unit)
        manager.ensureCacheReady(source, true).getOrThrow()!!.syncCompletion.await()
        val page = open(this)
        val slots = PlaybackSlots(page, 1).apply { index = 1 }
        driver.clear()
        page.refreshSource()
        slots.reconcile()
        assertEquals("c.jpg", (slots.items.single() as NetworkFile).fileName)
        slots.advance()
        assertEquals("d.jpg", (slots.items.single() as NetworkFile).fileName)
        page.refreshSource()
        slots.reconcile()
        assertEquals("a.jpg", (slots.items.single() as NetworkFile).fileName)
        assertEquals(0, driver.successorQueryCount())
    }

    @Test fun removingALargeFolderFindsSurvivorsWithoutPagingThroughDeletedFiles() = runBlocking {
        val original = List(2_000) { "photo-${it.toString().padStart(4, '0')}.jpg" }
        photos = { if (it == 0) original else listOf("added.jpg") + original.takeLast(8) }
        finish.complete(Unit)
        manager.ensureCacheReady(source, true).getOrThrow()!!.syncCompletion.await()
        val page = open(this)
        val slots = PlaybackSlots(page, 4)
        page.refreshSource()
        driver.clear()
        slots.reconcile()
        assertEquals(original.takeLast(8).take(4), slots.items.map { (it as NetworkFile).fileName })
        assertTrue(driver.successorQueryCount() > 0)
        val pages = driver.cachedItemSelects().count { it.contains("OFFSET", ignoreCase = true) }
        assertEquals(0, pages, "Resolving a removed image must not materialize any old media pages")
    }

    @Test fun exitSwitchAndReentryOnlyPublishToTheActiveSource() = runBlocking {
        withTimeout(10_000) {
            val session = Job(coroutineContext[Job])
            val page = CoroutineScope(coroutineContext + session)
            val old = open(page)
            val refresh = page.launch { old.refreshSource() }
            scanning.await()
            session.cancelAndJoin()
            assertTrue(refresh.isCancelled)
            val other = open(this, source.copy(host = "other-nas"))
            val reentered = open(this)
            finish.complete(Unit)
            while (reentered.generation == 0) delay(5)
            assertEquals(2, scans.get()) // Initial read and one shared scan.
            assertEquals("0.jpg", old.photo())
            assertEquals("other.jpg", other.photo())
            assertEquals("1.jpg", reentered.photo())
        }
    }

    @Test fun timerJoiningInitialSyncComputesOneDiffAndAwaitsPublication() = runBlocking {
        withTimeout(10_000) {
            open(this)
            val initial = async { manager.ensureCacheReady(source, true, forceRefresh = true).getOrThrow() }
            scanning.await()
            val page = open(this)
            val joined = CompletableDeferred<Unit>()
            cache.afterRefreshAcquireForTest = { joined.complete(Unit) }
            val timer = async {
                page.refreshSource()
                page.photo()
            }
            joined.await()
            finish.complete(Unit)
            initial.await()
            val atReturn = timer.await()
            while (page.generation == 0) delay(5)
            assertEquals(2, scans.get())
            assertEquals(1, driver.mediaDiffCount())
            assertEquals("1.jpg", atReturn)
            assertEquals(1, page.generation)
        }
    }

    @Test fun overlappingTimerRequestsShareOneScanAndOnePublication() = runBlocking {
        withTimeout(10_000) {
            val page = open(this)
            val first = async { page.refreshSource() }
            scanning.await()
            val joined = CompletableDeferred<Unit>()
            cache.afterRefreshAcquireForTest = { joined.complete(Unit) }
            val second = async { page.refreshSource() }
            joined.await()
            finish.complete(Unit)
            first.await()
            second.await()
            assertEquals("1.jpg", page.photo())
            assertEquals(2, scans.get())
            assertEquals(1, page.generation)
            assertEquals(1, driver.mediaDiffCount())
        }
    }

    @Test fun aSupersededScanAdoptsTheOtherWritersSuccessfulCommit() = runBlocking {
        withTimeout(10_000) {
            val page = open(this)
            val older = async { page.refreshSource() }
            scanning.await()
            val second = NetworkFileCacheService(db)
            try {
                second.ensureCacheReady(source, true, Listing(), forceRefresh = true)
                    .getOrThrow().completion.await()
                finish.complete(Unit)
                older.await()
                assertEquals("2.jpg", page.photo())
                assertEquals(1, page.generation)
            } finally {
                second.shutdownBackgroundRefreshes()
            }
        }
    }

    @Test fun supersededEmptyListingCannotClearThePlayingPage() = checkSupersededListing(emptyList())

    @Test fun supersededNonEmptyListingCannotReplaceThePlayingPage() = checkSupersededListing(listOf("late.jpg"))

    private fun checkSupersededListing(superseded: List<String>) = runBlocking {
        withTimeout(10_000) {
            photos = { scan ->
                when (scan) {
                    0 -> listOf("playing.jpg")
                    1 -> superseded
                    4 -> emptyList()
                    else -> listOf("new.jpg")
                }
            }
            finish.complete(Unit)
            manager.ensureCacheReady(source, true).getOrThrow()!!.syncCompletion.await()
            val ui = StandardTestDispatcher()
            val session = CoroutineScope(ui)
            val second = NetworkFileCacheService(db)
            try {
                val page = open(session)
                ui.scheduler.runCurrent()
                driver.clear()
                // Hold the page dispatcher after counting the soon-to-be superseded version.
                val pending = launch { page.refreshSource() }
                while (driver.mediaDiffCount() == 0) delay(5)
                second.ensureCacheReady(source, true, Listing(), forceRefresh = true)
                    .getOrThrow().completion.await()
                suspend fun drain(refresh: Job) {
                    while (!refresh.isCompleted) {
                        ui.scheduler.runCurrent()
                        delay(5)
                    }
                }
                drain(pending)
                assertEquals(0, page.generation)
                assertEquals("playing.jpg", page.photo())
                drain(launch { page.refreshSource() })
                assertEquals("new.jpg", page.photo())
                drain(launch { page.refreshSource() })
                assertEquals(0, page.totalCount, "A current empty listing must still be published")
            } finally {
                session.cancel()
                ui.scheduler.runCurrent()
                second.shutdownBackgroundRefreshes()
            }
        }
    }

    @Test fun timerDoesNotLoseTheNextVersionWhileAnEarlierPageIsPending() = runBlocking {
        withTimeout(10_000) {
            open(this)
            val initial = async { manager.ensureCacheReady(source, true, forceRefresh = true).getOrThrow() }
            scanning.await()
            // Hold publication on the page dispatcher while a second sync becomes ready.
            val ui = StandardTestDispatcher()
            val session = CoroutineScope(ui)
            try {
                val page = open(session)
                driver.clear()
                finish.complete(Unit)
                initial.await()
                while (driver.mediaDiffCount() == 0) {
                    ui.scheduler.runCurrent()
                    delay(5)
                }
                val timer = async {
                    page.refreshSource()
                    page.photo()
                }
                while (!timer.isCompleted) {
                    ui.scheduler.runCurrent()
                    delay(5)
                }
                assertEquals(3, scans.get())
                assertEquals("2.jpg", timer.await())
                assertEquals("2.jpg", page.photo())
            } finally {
                session.cancel()
                ui.scheduler.runCurrent()
            }
        }
    }

    @Test fun intervalChangeDuringAnUnchangedScanPreservesTheNextDeletionSuccessor() = runBlocking {
        withTimeout(10_000) {
            photos = { if (it < 2) listOf("a.jpg", "b.jpg", "c.jpg", "d.jpg") else listOf("b.jpg", "d.jpg") }
            val page = open(this)
            val slots = PlaybackSlots(page, 1).apply { index = 2 }
            val hours = mutableIntStateOf(1)
            val ui = StandardTestDispatcher()
            val timer = launch(ui) { runSourceRefreshLoop({ hours.intValue }) { page.refreshSource() } }
            try {
                ui.scheduler.advanceTimeBy(3_600_001L)
                while (!scanning.isCompleted) {
                    ui.scheduler.runCurrent()
                    delay(5)
                }
                hours.intValue = 3
                Snapshot.sendApplyNotifications()
                ui.scheduler.runCurrent()
                finish.complete(Unit)
                while (page.generation == 0) {
                    ui.scheduler.advanceTimeBy(3 * 3_600_000L)
                    delay(5)
                }
                slots.reconcile()
                assertEquals("d.jpg", (slots.items.single() as NetworkFile).fileName)
                assertEquals(3, scans.get())
            } finally {
                timer.cancel()
                ui.scheduler.runCurrent()
            }
        }
    }

    private inner class Listing : SmbSourceRepo {
        override suspend fun streamItems(
            remoteApi: Smb, recursive: Boolean, filter: ((NetworkFile) -> Boolean)?,
            batchSize: Int, onBatch: suspend (List<NetworkFile>) -> Unit,
        ): Result<Long> {
            val files = if (remoteApi == source) {
                val scan = scans.getAndIncrement()
                if (scan == 1) {
                    scanning.complete(Unit)
                    finish.await()
                }
                photos(scan)
            } else listOf("other.jpg")
            onBatch(files.map { NetworkFile(remoteApi, "/album/$it", it, false, 1, "image/jpeg", "1") })
            return Result.success(files.size.toLong())
        }

        override suspend fun getFileDirItems(remoteApi: Smb) = Result.success(emptyList<NetworkFile>())
        override suspend fun getItem(remoteApi: Smb): Result<NetworkFile> = error("Unexpected single file read")
        override suspend fun getItems(remoteApi: Smb, recursive: Boolean, filter: ((NetworkFile) -> Boolean)?):
            Result<List<NetworkFile>> = error("Unexpected unpaged read")
    }
}
