package com.alpha.showcase.common.ui.play

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.alpha.showcase.common.mtphoto.MTPhotoFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackSourceRefreshTest {
    private val hour = 3_600_000L

    @Test
    fun pendingDeletionKeepsTheTimerPausedUntilTheSuccessorPageArrives() = runTest {
        val nextPage = CompletableDeferred<List<Any>>()
        val data = PagingPlayItems(2, listOf("a", "b"), pageSize = 2,
            coroutineScope = backgroundScope, loadPage = { _, _ -> nextPage.await() })
        val controller = InfinitePagerController(data, PagerState(currentPage = 10) { 100 })
        data.refreshPrepared {
            PreparedPagingRefresh(4, listOf("inserted1", "inserted2"), { true },
                locateSuccessor = { if (it == "a") 2 else null })
        }
        testScheduler.runCurrent()
        controller.reconcile()
        assertTrue(controller.refreshPending)
        assertEquals("a", controller.item(10))
        nextPage.complete(listOf("b", "c"))
        testScheduler.runCurrent()
        controller.reconcile()
        assertFalse(controller.refreshPending)
        assertEquals("b", controller.item(10))
        assertEquals("c", controller.item(11))
    }

    @Test
    fun renamedMtPhotoStillFollowsTheDeletedPhoto() = runTest {
        val photo = MTPhotoFile("source", 1, 42, "hash", "a.jpg", "date", "image/jpeg", 100, 100)
        val before = DataWithType(photo, "jpg")
        val renamed = DataWithType(photo.copy(fileName = "after.jpg"), "jpg")
        assertEquals(stableMediaKey(before), stableMediaKey(renamed))
        val items = PagingPlayItems.fromList(listOf("removed", before, "last"), backgroundScope)
        val slots = PlaybackSlots(items, 1)
        items.publishSourceRefresh { PreparedPagingRefresh(2, listOf("last", renamed), { true }) }
        slots.reconcile()
        assertEquals(renamed, slots.items.single())
    }

    @Test
    fun finitePagerKeepsTheComposedPageKeyUntilRemeasure() = runTest {
        val data = PagingPlayItems(3, listOf("a", "b", "c"), coroutineScope = backgroundScope,
            loadPage = { _, _ -> listOf("new", "a", "b") })
        val controller = FinitePagerCountController(data) { null }
        val pager = PagerState(currentPage = 0) { controller.displayCount }
        val visibleKey = controller.pageKey(0)
        val removedKey = controller.pageKey(2)
        backgroundScope.launch { controller.observeAndReconcile(pager) }
        testScheduler.runCurrent()
        data.refresh(3)
        testScheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()

        // The old composition can recompose before the pager receives its new index.
        assertEquals("new", controller.item(0))
        assertEquals(1, controller.pageForKey(visibleKey))
        assertEquals("a", controller.item(checkNotNull(controller.pageForKey(visibleKey))))
        assertEquals(null, controller.pageForKey(removedKey))
    }

    @Test
    fun finitePagerUsesTheOldSuccessorAfterInsertionAndCurrentDeletion() = runTest {
        val old = listOf("a", "b", "c", "d", "e")
        val fresh = listOf("0", "a", "b", "d", "e")
        val data = PagingPlayItems(old.size, old, coroutineScope = backgroundScope,
            loadPage = { _, _ -> fresh })
        val controller = FinitePagerCountController(data) { null }
        val pager = PagerState(currentPage = 2) { controller.displayCount }
        backgroundScope.launch { controller.observeAndReconcile(pager) }
        testScheduler.runCurrent()
        assertEquals("c", controller.item(pager.currentPage))
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertEquals("d", controller.item(pager.currentPage))
        assertEquals("e", controller.item(pager.currentPage + 1))
    }

    @Test
    fun infinitePagerFindsSurvivingSuccessorAfterEarlierRefreshShiftedTheIndex() = runTest {
        val old = listOf("b", "c", "d", "e", "f")
        var fresh = listOf("a") + old
        val data = PagingPlayItems(old.size, old, coroutineScope = backgroundScope,
            loadPage = { _, _ -> fresh })
        val controller = InfinitePagerController(data, PagerState(currentPage = 11) { 100 })
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        controller.reconcile()
        assertEquals("c", controller.item(11))
        fresh = listOf("b", "e", "f")
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        controller.reconcile()
        assertEquals("e", controller.item(11))
        assertEquals("f", controller.item(12))
    }

    @Test
    fun overdueRefreshWaitsForVisibilityAndRunsOnceOnResume() = runTest {
        val visible = mutableStateOf(true)
        var calls = 0
        backgroundScope.launch { runSourceRefreshLoop({ 1 }, { visible.value }) { calls++ } }
        testScheduler.advanceTimeBy(1_800_000L)
        visible.value = false
        Snapshot.sendApplyNotifications()
        testScheduler.advanceTimeBy(8_000_000L)
        assertEquals(0, calls)
        visible.value = true
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertEquals(1, calls)
    }

    @Test
    fun hidingAsTheDeadlineArrivesDefersTheScanUntilResume() = runTest {
        val visible = mutableStateOf(true)
        var calls = 0
        backgroundScope.launch { runSourceRefreshLoop({ 1 }, { visible.value }) { calls++ } }
        testScheduler.runCurrent()
        backgroundScope.launch {
            delay(hour)
            visible.value = false
            Snapshot.sendApplyNotifications()
        }
        testScheduler.advanceTimeBy(hour + 1)
        assertEquals(0, calls)
        visible.value = true
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertEquals(1, calls)
    }

    @Test
    fun changingIntervalWhileHiddenReplacesAnOverdueRefresh() = runTest {
        val visible = mutableStateOf(false)
        val hours = mutableIntStateOf(1)
        var calls = 0
        backgroundScope.launch {
            runSourceRefreshLoop({ hours.intValue }, { visible.value }) { calls++ }
        }
        testScheduler.advanceTimeBy(2 * hour)
        hours.intValue = 3
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        visible.value = true
        Snapshot.sendApplyNotifications()
        testScheduler.advanceTimeBy(3 * hour)
        assertEquals(0, calls)
        testScheduler.runCurrent()
        assertEquals(1, calls)
    }

    @Test
    fun gridFollowsItsVisibleItemWhenItsPositionChanges() = runTest {
        val updated = listOf("added", "first", "visible")
        val data = PagingPlayItems(2, listOf("first", "visible"), coroutineScope = backgroundScope,
            loadPage = { _, _ -> updated })
        val position = mutableIntStateOf(1)
        backgroundScope.launch {
            data.observeGridAnchor({ position.intValue }) { position.intValue = it }
        }
        testScheduler.runCurrent()
        data.refresh(updated.size)
        testScheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertEquals(2, position.intValue)
        assertEquals("visible", data[position.intValue])
    }

    @Test
    fun infinitePagerFollowsNewNeighboursAcrossConsecutiveUpdates() = runTest {
        var updated = listOf("added", "first", "second")
        val data = PagingPlayItems(2, listOf("first", "second"), coroutineScope = backgroundScope,
            loadPage = { _, _ -> updated })
        val controller = InfinitePagerController(data, PagerState(currentPage = 10) { 100 })
        data.refresh(updated.size)
        testScheduler.runCurrent()
        controller.reconcile()
        assertEquals("first", controller.item(10))
        assertEquals("second", controller.item(11))
        updated = listOf("first", "new", "second")
        data.refresh(updated.size)
        testScheduler.runCurrent()
        controller.reconcile()
        assertEquals("first", controller.item(10))
        assertEquals("new", controller.item(11))
    }

    @Test
    fun waitsForFirstIntervalRetriesAfterFailureAndStopsOnExit() = runTest {
        var refreshes = 0
        val gate = CompletableDeferred<Unit>()
        val job = launch {
            runSourceRefreshLoop({ 3 }) {
                if (++refreshes == 1) error("network unavailable")
                gate.await()
            }
        }
        val interval = 3 * hour
        testScheduler.advanceTimeBy(interval)
        assertEquals(0, refreshes)
        testScheduler.runCurrent()
        assertEquals(1, refreshes)
        testScheduler.advanceTimeBy(interval * 3)
        assertEquals(2, refreshes, "a long scan must not overlap another scan")
        gate.complete(Unit)
        testScheduler.runCurrent()
        job.cancelAndJoin()
        testScheduler.advanceTimeBy(interval * 2)
        assertEquals(2, refreshes)
    }

    @Test
    fun offNeverRequestsAnUpdate() = runTest {
        var calls = 0
        backgroundScope.launch { runSourceRefreshLoop({ 0 }) { calls++ } }
        testScheduler.advanceTimeBy(48 * hour)
        assertEquals(0, calls)
    }

    @Test
    fun intervalChangesWhileWaitingRestartTheDelayAndOffCancelsIt() = runTest {
        val hours = mutableIntStateOf(1)
        var calls = 0
        backgroundScope.launch { runSourceRefreshLoop({ hours.intValue }) { calls++ } }
        testScheduler.advanceTimeBy(hour / 2)
        hours.intValue = 3
        Snapshot.sendApplyNotifications()
        testScheduler.advanceTimeBy(3 * hour)
        assertEquals(0, calls)
        testScheduler.runCurrent()
        assertEquals(1, calls)
        hours.intValue = 0
        Snapshot.sendApplyNotifications()
        testScheduler.advanceTimeBy(24 * hour)
        assertEquals(1, calls)
        hours.intValue = 1
        Snapshot.sendApplyNotifications()
        testScheduler.advanceTimeBy(hour)
        assertEquals(1, calls)
        testScheduler.runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun changingIntervalKeepsOneLongScanAndStartsTheNewDelayAfterItFinishes() = runTest {
        val hours = mutableIntStateOf(1)
        val gate = CompletableDeferred<Unit>()
        var starts = 0
        var finishes = 0
        backgroundScope.launch {
            runSourceRefreshLoop({ hours.intValue }) {
                starts++
                gate.await()
                finishes++
            }
        }
        testScheduler.advanceTimeBy(hour)
        testScheduler.runCurrent()
        assertEquals(1, starts)
        hours.intValue = 3
        Snapshot.sendApplyNotifications()
        testScheduler.advanceTimeBy(12 * hour)
        assertEquals(1, starts)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, finishes)
        testScheduler.advanceTimeBy(3 * hour)
        assertEquals(1, starts)
        testScheduler.runCurrent()
        assertEquals(2, finishes)
    }

    @Test
    fun switchingOffDuringAScanLetsItPublishOnceAndPreventsTheNextScan() = runTest {
        val hours = mutableIntStateOf(1)
        val gate = CompletableDeferred<Unit>()
        var published = 0
        backgroundScope.launch {
            runSourceRefreshLoop({ hours.intValue }) {
                gate.await()
                published++
            }
        }
        testScheduler.advanceTimeBy(hour)
        testScheduler.runCurrent()
        hours.intValue = 0
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, published)
        testScheduler.advanceTimeBy(48 * hour)
        assertEquals(1, published)
    }

    @Test
    fun switchingSourceOrLeavingPlaybackCancelsTheSessionScanAndTimer() = runTest {
        val events = mutableListOf<String>()
        fun play(source: String) = backgroundScope.launch {
            runPagingSession(
                warningDelayMillis = 0,
                shouldWarn = false,
                load = { session ->
                    session.launch {
                        runSourceRefreshLoop({ 1 }) {
                            events += "start $source"
                            try {
                                awaitCancellation()
                            } finally {
                                events += "stop $source"
                            }
                        }
                    }
                },
                onLoaded = {},
                onWarning = {},
            )
        }
        val first = play("a")
        testScheduler.advanceTimeBy(hour)
        testScheduler.runCurrent()
        first.cancelAndJoin()
        val next = play("b")
        testScheduler.advanceTimeBy(hour)
        testScheduler.runCurrent()
        next.cancelAndJoin()
        testScheduler.advanceTimeBy(24 * hour)
        assertEquals(listOf("start a", "stop a", "start b", "stop b"), events)
    }

    @Test
    fun staticSourceCanGrowBeyondItsInitialSizeWithoutLosingTheNextItem() = runTest {
        val paging = PagingPlayItems.fromList(listOf("first"), backgroundScope)
        paging.refreshPrepared {
            PreparedPagingRefresh(2, listOf("first", "second"), { true })
        }
        testScheduler.runCurrent()
        assertEquals("second", paging.peekLoaded(1))
    }

    @Test
    fun idleInfinitePagerCanAdvanceFromASingleImageWhenTheSourceGrows() = runTest {
        val paging = PagingPlayItems(
            totalCount = 1,
            initialPage = listOf("first"),
            coroutineScope = backgroundScope,
            loadPage = { _, _ -> listOf("first", "second") },
        )
        val pager = PagerState { 100 }
        val controller = InfinitePagerController(paging, pager)
        paging.refresh(2)
        testScheduler.runCurrent()
        controller.reconcile()
        assertEquals(2, controller.displaySize)
        assertEquals("first", controller.item(0))
        assertEquals("second", controller.item(1))
    }
}
