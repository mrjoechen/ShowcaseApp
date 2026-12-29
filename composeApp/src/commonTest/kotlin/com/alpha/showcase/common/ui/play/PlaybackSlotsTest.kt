package com.alpha.showcase.common.ui.play

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackSlotsTest {
    @Test fun gridKeysDistinguishRepeatedUrlsAndPendingPagesAcrossRefreshes() = runTest {
        val data = PagingPlayItems(5, listOf("a", "a", "b"), pageSize = 3, coroutineScope = this,
            loadPage = { _, _ -> emptyList() })
        val keys = (0 until 5).map(data::gridKey)
        assertEquals(5, keys.distinct().size)
        assertEquals((0 until 5).toList(), keys.map(data::gridIndex))
        data.refreshPrepared { PreparedPagingRefresh(3, listOf("b", "a", "a"), { true }) }
        testScheduler.runCurrent()
        assertEquals(listOf(1, 2, 0, -1, -1), keys.map(data::gridIndex))
    }

    @Test fun scrollingDuringGridSuccessorLookupKeepsTheNewPosition() = checkGridScroll(userScroll = true)

    @Test fun automaticScrollDuringGridLookupKeepsTheDeletedPhotosSuccessor() = checkGridScroll(userScroll = false)

    private fun checkGridScroll(userScroll: Boolean) = runTest {
        val lookup = CompletableDeferred<Int>()
        val data = PagingPlayItems.fromList(listOf("a", "b", "c", "d"), this)
        val position = mutableIntStateOf(0)
        val scroll = WaterfallAutoScrollPauseState()
        var requests = 0
        backgroundScope.launch {
            data.observeGridAnchor({ position.intValue }, { scroll.userScrollVersion }) { position.intValue = it }
        }
        testScheduler.runCurrent()
        data.refreshPrepared {
            PreparedPagingRefresh(3, listOf("b", "c", "d"), { true },
                locateSuccessor = { requests++; lookup.await() })
        }
        testScheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertEquals(1, requests)
        if (userScroll) scroll.onUserScroll(123L)
        position.intValue = 2
        Snapshot.sendApplyNotifications()
        lookup.complete(0)
        testScheduler.runCurrent()
        assertEquals(if (userScroll) 2 else 0, position.intValue)
        assertEquals(1, requests)
    }

    @Test fun timerCannotSkipSuccessorDuringLookupOrPageLoad() = runTest {
        val lookup = CompletableDeferred<Int>()
        val page = CompletableDeferred<List<Any>>()
        val data = PagingPlayItems(2, listOf("a", "b"), pageSize = 2, coroutineScope = this,
            loadPage = { _, _ -> page.await() })
        val slots = PlaybackSlots(data, 1)
        data.refreshPrepared {
            PreparedPagingRefresh(4, listOf("0", "1"), { true }, locateSuccessor = { lookup.await() })
        }
        testScheduler.runCurrent()
        val reconcile = launch { slots.reconcile() }
        testScheduler.runCurrent()
        val firstStep = slots.step
        slots.advance()
        assertEquals("a", slots.items.single())
        assertEquals(firstStep + 1, slots.step, "An expired timer needs a new key even when its turn is deferred")
        lookup.complete(2)
        reconcile.join()
        slots.advance()
        assertEquals("a", slots.items.single())
        page.complete(listOf("b", "c"))
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals("b", slots.items.single())
        slots.advance()
        assertEquals("c", slots.items.single())
    }

    @Test fun manualStepWinsDuringSuccessorLookup() = runTest {
        val lookup = CompletableDeferred<Int>()
        val data = PagingPlayItems.fromList(listOf("a", "b"), this)
        val slots = PlaybackSlots(data, 1)
        data.refreshPrepared {
            PreparedPagingRefresh(2, listOf("b", "c"), { true }, locateSuccessor = { lookup.await() })
        }
        testScheduler.runCurrent()
        val reconcile = launch { slots.reconcile() }
        testScheduler.runCurrent()
        slots.index = 1
        lookup.complete(0)
        reconcile.join()
        assertEquals("c", slots.items.single())
    }

    @Test fun failedSuccessorPageCannotBlockPlaybackForever() = runTest {
        var attempts = 0
        val data = PagingPlayItems(2, listOf("a", "b"), pageSize = 2, coroutineScope = this,
            loadPage = { _, _ -> attempts++; emptyList() })
        val slots = PlaybackSlots(data, 1)
        data.refreshPrepared {
            PreparedPagingRefresh(3, listOf("0", "1"), { true }, locateSuccessor = { 2 })
        }
        testScheduler.runCurrent()
        slots.reconcile()
        repeat(MAX_ANCHOR_LOAD_ATTEMPTS) {
            testScheduler.runCurrent()
            slots.reconcile()
        }
        assertEquals(MAX_ANCHOR_LOAD_ATTEMPTS, attempts)
        slots.advance()
        assertEquals("0", slots.items.single())
    }

    @Test fun deletingCurrentAndNextPhotoSkipsToFirstSurvivingSuccessor() = runTest {
        val old = listOf("a", "b", "c", "d", "e", "f")
        val fresh = listOf("b", "e", "f")
        val data = PagingPlayItems(old.size, old, coroutineScope = this, loadPage = { _, _ -> fresh })
        val slots = PlaybackSlots(data, 1)
        slots.index = 2
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals("e", slots.items.single())
        slots.advance()
        assertEquals("f", slots.items.single())
    }

    @Test fun deletingLastPhotoWrapsToFirstSurvivorAfterEarlierDeletion() = runTest {
        val old = listOf("a", "b", "c", "d", "e")
        val fresh = listOf("b", "c", "d")
        val data = PagingPlayItems(old.size, old, coroutineScope = this, loadPage = { _, _ -> fresh })
        val slots = PlaybackSlots(data, 1)
        slots.index = old.lastIndex
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals("b", slots.items.single())
        slots.advance()
        assertEquals("c", slots.items.single())
    }

    @Test fun deletedGridPhotoSkipsOccupiedAndRemovedSuccessorsAfterInsertions() = runTest {
        val old = listOf("a", "b", "c", "d", "e", "f")
        val fresh = listOf("0", "1", "a", "c", "e", "f")
        val data = PagingPlayItems(old.size, old, coroutineScope = this, loadPage = { _, _ -> fresh })
        val slots = PlaybackSlots(data, 3)
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals(listOf("a", "e", "c"), slots.items)
        slots.advance(0)
        assertEquals(listOf("f", "e", "c"), slots.items)
    }

    @Test fun insertionBeforeCurrentPhotoPreservesProgressAndContinuesInNewOrder() = runTest {
        val old = listOf("a", "c", "e")
        val fresh = listOf("a", "b", "c", "d", "e")
        val data = PagingPlayItems(old.size, old, coroutineScope = this, loadPage = { _, _ -> fresh })
        val slots = PlaybackSlots(data, 1)
        slots.advance()
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals(1, slots.step)
        assertEquals("c", slots.items.single())
        assertEquals(2, slots.index)
        slots.advance()
        assertEquals("d", slots.items.single())
    }

    @Test fun gridReplacesOnlyDeletedSlotsAndKeepsCyclingThroughNewItems() = runTest {
        val old = listOf("a", "b", "c", "d", "e")
        val fresh = listOf("new", "a", "b", "d", "e")
        val data = PagingPlayItems(old.size, old, coroutineScope = this, loadPage = { _, _ -> fresh })
        val slots = PlaybackSlots(data, 3)
        slots.advance(0)
        data.refresh(fresh.size)
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals(listOf("d", "b", "e"), slots.items)
        slots.advance(1)
        assertEquals(listOf("d", "new", "e"), slots.items)
    }

    @Test fun displacedPhotoStaysVisibleUntilTheShuffledPageArrives() = runTest {
        val data = PagingPlayItems(2, listOf("a", "b"), pageSize = 2, coroutineScope = this,
            loadPage = { offset, _ -> if (offset == 0) listOf("c", "d") else listOf("e", "a") },
            locateIndex = { if (it == "a") 2 else null },
        )
        val slots = PlaybackSlots(data, 1)
        data.refresh(4)
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals("a", slots.items.single())
        testScheduler.runCurrent()
        slots.reconcile()
        assertEquals(3, slots.index)
        slots.advance()
        assertEquals("c", slots.items.single())
    }
}
