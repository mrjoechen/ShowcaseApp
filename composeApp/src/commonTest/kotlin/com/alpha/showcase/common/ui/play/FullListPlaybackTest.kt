package com.alpha.showcase.common.ui.play

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FullListPlaybackTest {
    private class CountingList(private val photos: List<String>) : AbstractList<String>() {
        var reads = 0
        override val size get() = photos.size
        override fun get(index: Int): String {
            reads++
            return photos[index]
        }
    }

    @Test fun firstGridLayoutAndAnchorLookupDoNotScanTheAlbum() = runTest {
        val photos = CountingList(List(10_000) { "photo-$it" })
        val items = PagingPlayItems.fromList(photos, backgroundScope)
        photos.reads = 0
        val key = items.gridKey(9_999)
        assertEquals(9_999, items.gridIndex(key))
        assertEquals(9_999, items.indexOfLoaded("photo-9999"))
        assertTrue(photos.reads < 10, "A single visible tile read ${photos.reads} entries")
    }

    @Test fun refreshedGridKeepsDuplicateKeysWithoutRebuildingOnFirstRead() = runTest {
        val items = PagingPlayItems.fromList(listOf("same:url", "other", "same:url"), backgroundScope)
        val first = items.gridKey(0)
        val second = items.gridKey(2)
        assertNotEquals(first, second)
        val fresh = CountingList(List(10_000) { "new-$it" } + listOf("same:url", "same:url"))
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        fresh.reads = 0
        assertEquals(first, items.gridKey(10_000))
        assertEquals(second, items.gridKey(10_001))
        assertEquals(10_001, items.gridIndex(second))
        assertEquals(10_000, items.indexOfLoaded("same:url"))
        assertEquals(null, items.indexOfLoaded("other"))
        assertTrue(fresh.reads < 10, "The grid scanned ${fresh.reads} entries after publication")
    }

    @Test fun deletedDuplicateUsesItsOwnOldPositionToChooseASuccessor() = runTest {
        val old = listOf("a", "x", "b", "x", "c")
        val items = PagingPlayItems.fromList(old, backgroundScope)
        val slots = PlaybackSlots(items, 1).apply { index = 3 }
        val fresh = listOf("new", "a", "b", "last", "c")
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        slots.reconcile()
        assertEquals("c", slots.items.single())
    }

    @Test fun deletingBeforeARepeatedPhotoContinuesAtThatOccurrence() = runTest {
        val items = PagingPlayItems.fromList(listOf("a", "b", "x", "a", "c"), backgroundScope)
        val slots = PlaybackSlots(items, 1).apply { index = 2 }
        val fresh = listOf("a", "b", "a", "c")
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        slots.reconcile()
        assertEquals(2, slots.index)
        slots.advance()
        assertEquals("c", slots.items.single())
    }

    @Test fun aRepeatedPhotoKeepsItsPositionUntilThatOccurrenceIsDeleted() = runTest {
        val items = PagingPlayItems.fromList(listOf("a", "b", "a", "c"), backgroundScope)
        val slots = PlaybackSlots(items, 1).apply { index = 2 }
        val expanded = listOf("new", "a", "b", "a", "c")
        items.publishSourceRefresh { PreparedPagingRefresh(expanded.size, expanded, { true }) }
        slots.reconcile()
        assertEquals(3, slots.index)
        val reduced = listOf("a", "b", "c")
        items.publishSourceRefresh { PreparedPagingRefresh(reduced.size, reduced, { true }) }
        slots.reconcile()
        assertEquals("c", slots.items.single())
    }

    @Test fun multipleDeletionRangesWrapToFirstSurvivorInTheOldOrder() = runTest {
        val old = listOf("a", "b", "c", "d", "e", "f", "g", "h")
        val items = PagingPlayItems.fromList(old, backgroundScope)
        val fresh = listOf("inserted", "f", "b")
        val slots = old.indices.map { i -> PlaybackSlots(items, 1).apply { index = i } }
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        slots.forEach { it.reconcile() }
        assertEquals(listOf("b", "b", "f", "f", "f", "f", "b", "b"), slots.map { it.items.single() })
    }

    @Test fun skippedGenerationDoesNotUseAnUnrelatedGapAtTheSamePosition() = runTest {
        val items = PagingPlayItems.fromList(listOf("a", "b", "c"), backgroundScope)
        val slots = PlaybackSlots(items, 1).apply { index = 1 }
        val intermediate = listOf("a", "unrelated", "e", "b", "c")
        val fresh = listOf("e", "c", "a")
        items.publishSourceRefresh { PreparedPagingRefresh(intermediate.size, intermediate, { true }) }
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        assertEquals(null, items.successorOf("b", oldIndex = 1, oldGeneration = 0))
        slots.reconcile()
        assertEquals("c", slots.items.single())
    }

    @Test fun gridUsesPreviousVisibleIndexWhenShrinkingAlsoClampsThePosition() = runTest {
        val items = PagingPlayItems.fromList(listOf("a", "b", "c", "d", "e"), backgroundScope)
        val position = mutableIntStateOf(4)
        backgroundScope.launch {
            items.observeGridAnchor({ position.intValue }) { position.intValue = it }
        }
        testScheduler.runCurrent()
        val fresh = listOf("new", "a", "b")
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        position.intValue = 2
        Snapshot.sendApplyNotifications()
        testScheduler.runCurrent()
        assertEquals(1, position.intValue)
    }

    @Test fun virtualPagerUsesShiftedOldIndexAfterInsertionAndDeletion() = runTest {
        val items = PagingPlayItems.fromList(listOf("a", "b", "c"), backgroundScope)
        val pager = InfinitePagerController(items, PagerState(currentPage = 10) { 100 })
        val expanded = listOf("new", "other", "a", "b", "c")
        items.publishSourceRefresh { PreparedPagingRefresh(expanded.size, expanded, { true }) }
        pager.reconcile()
        assertEquals("b", pager.item(10))
        val fresh = listOf("new", "other", "a", "newer", "c")
        items.publishSourceRefresh { PreparedPagingRefresh(fresh.size, fresh, { true }) }
        pager.reconcile()
        assertEquals("c", pager.item(10))
    }
}
