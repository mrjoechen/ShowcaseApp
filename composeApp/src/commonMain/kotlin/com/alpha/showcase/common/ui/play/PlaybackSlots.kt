package com.alpha.showcase.common.ui.play

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.toMutableStateList

/** Follow the focused tile or the top visible tile when the sorted rows move. */
internal suspend fun PagingPlayItems.observeGridAnchor(
    index: () -> Int,
    interactionVersion: () -> Int = index,
    onShift: (Int) -> Unit,
) {
    var previousGeneration = generation
    var previousIndex = index()
    var anchor = peekLoaded(previousIndex)
    snapshotFlow {
        val position = index()
        Triple(generation, position, peekLoaded(position))
    }.collect { (revision, position, item) ->
        if (revision == previousGeneration || isEmpty) {
            anchor = item
            previousIndex = position
        } else {
            val interaction = interactionVersion()
            val target = indexOfAnchor(anchor, previousIndex, previousGeneration)
                ?: locate(anchor) ?: successorOf(anchor, previousIndex, previousGeneration)
            if (generation != revision) return@collect
            val current = index()
            if (interactionVersion() != interaction) {
                // Scrolling during the lookup already selected a tile in this revision.
                anchor = peekLoaded(current)
                previousIndex = current
            } else {
                val next = target ?: position.coerceIn(0, size - 1)
                if (next != current) onShift(next)
                anchor = peekLoaded(next)
                previousIndex = next
            }
        }
        previousGeneration = revision
    }
}

/** Keeps the visible photos in their slots while a changed sort position is resolved. */
internal class PlaybackSlots(private val data: PagingPlayItems, count: Int) {
    private data class Slot(
        val index: Int,
        val item: Any,
        val generation: Int,
        val loading: Boolean,
        val preserveIdentity: Boolean = false,
        val refreshStartRevision: Int? = null,
    )

    private fun slotAt(index: Int): Slot {
        val item = data[index] // Also requests this page and its neighbours.
        return Slot(index, item, data.generation, loading = data.peekLoaded(index) == null)
    }

    private fun pendingSlot(index: Int, item: Any, preserveIdentity: Boolean): Slot {
        val revision = data.pageAttemptRevision(index).revision
        data.preload(index)
        return Slot(index, item, data.generation, loading = true,
            preserveIdentity = preserveIdentity, refreshStartRevision = revision)
    }

    private val slots = List(count) { slotAt(it % data.size.coerceAtLeast(1)) }.toMutableStateList()
    private var lastSlot = count - 1
    val items: List<Any> get() = slots.map { it.item }

    // A step resets the timer. Repositioning the same photo does not.
    var step by mutableIntStateOf(0)
        private set

    var index: Int
        get() = slots.first().index
        set(value) {
            if (value != index) replace(0, value)
        }

    private fun replace(slot: Int, index: Int) {
        slots[slot] = slotAt(index)
        lastSlot = slot
        step++
    }

    fun advance(slot: Int = 0) {
        if (data.isEmpty) return
        if (slots.any { it.generation != data.generation || it.refreshStartRevision != null }) {
            // A timer expired during a lookup. Rearm it without consuming the successor.
            // Manual navigation goes through index and still wins over pending work.
            step++
            return
        }
        val next = (slots[lastSlot].index + 1) % data.size
        replace(slot, availableIndex(next, slots.map { it.index }.toSet()))
    }

    private fun availableIndex(start: Int, occupied: Set<Int>): Int {
        var index = start
        if (occupied.size < data.size) {
            while (index in occupied) index = (index + 1) % data.size
        }
        return index
    }

    suspend fun reconcile() {
        if (data.isEmpty) return
        val generation = data.generation
        val removed = mutableListOf<Int>()
        for (i in slots.indices) {
            val old = slots[i]
            if (old.generation == generation) {
                if (old.loading && data.peekLoaded(old.index) != null) {
                    // Prefer the original identity once its page has arrived.
                    val exact = if (old.preserveIdentity) data.indexOfLoaded(old.item) else null
                    slots[i] = slotAt(exact ?: old.index)
                } else if (old.refreshStartRevision != null) {
                    val attempts = data.pageAttemptRevision(old.index).revision - old.refreshStartRevision
                    if (attempts < MAX_ANCHOR_LOAD_ATTEMPTS) {
                        data.preload(old.index)
                    } else {
                        // Keep the last frame until the next turn, even if the page failed.
                        slots[i] = old.copy(refreshStartRevision = null)
                    }
                }
                continue
            }
            val index = data.indexOfAnchor(old.item, old.index, old.generation) ?: data.locate(old.item)
            if (generation != data.generation) return
            if (slots[i] !== old) continue // A manual step won the race with the lookup.
            when {
                index == null -> removed += i
                data.peekLoaded(index) != null -> slots[i] = slotAt(
                    data.indexOfAnchor(old.item, old.index, old.generation) ?: index
                )
                else -> slots[i] = pendingSlot(index, old.item, preserveIdentity = true)
            }
        }
        if (removed.isEmpty()) return
        val occupied = slots.filter { it.generation == generation }.mapTo(mutableSetOf()) { it.index }
        for (i in removed) {
            val old = slots[i]
            if (old.generation == generation) continue
            val next = data.successorOf(old.item, old.index, old.generation)
            if (data.generation != generation) return
            if (slots[i] !== old) continue
            val target = availableIndex(next ?: (old.index % data.size), occupied)
            slots[i] = if (data.peekLoaded(target) != null) {
                slotAt(target)
            } else {
                // Keep the last frame instead of displaying the page-zero fallback.
                pendingSlot(target, old.item, preserveIdentity = false)
            }
            occupied += target
        }
    }
}

@Composable
internal fun rememberPlaybackSlots(data: PagingPlayItems, count: Int = 1): PlaybackSlots {
    val slots = remember(data, count) { PlaybackSlots(data, count) }
    LaunchedEffect(slots) {
        snapshotFlow { data.generation to data.pagesRevision }.collect { slots.reconcile() }
    }
    return slots
}
