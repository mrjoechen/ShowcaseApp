package com.alpha.showcase.common.ui.play

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.alpha.showcase.common.mtphoto.MTPhotoFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackSourceRefreshTest {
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
        val successor = listSuccessors(listOf("removed", before, "last"), listOf("last", renamed))
        assertEquals(1, successor("removed"))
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
        backgroundScope.launch { runSourceRefreshLoop(1, { visible.value }) { calls++ } }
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
            runSourceRefreshLoop(3) {
                if (++refreshes == 1) error("network unavailable")
                gate.await()
            }
        }
        val interval = 3 * 3_600_000L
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
        backgroundScope.launch { runSourceRefreshLoop(0) { calls++ } }
        testScheduler.advanceTimeBy(48 * 3_600_000L)
        assertEquals(0, calls)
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
