package com.alpha.showcase.common.ui.play

/**
 * A complete in-memory source has no database index. Prepare one alongside the
 * list so layout and playback can share its positions without scanning the album.
 * Only repeated identities need occurrence numbers. Grid keys remain saveable
 * strings and are formatted only for the requested tiles.
 */
internal class PlaybackListIndex(
    private val items: List<Any>,
    previous: List<Any> = emptyList(),
    previousIndex: PlaybackListIndex? = null,
) {
    private val first = HashMap<String, Int>(items.size)
    private val repeats = mutableMapOf<String, MutableList<Int>>()
    private val occurrence = mutableMapOf<Int, Int>()
    // Only integer positions and ordinals cross one refresh. Holding the
    // previous index here would keep every older list reachable.
    private val previousOccurrence = previousIndex?.occurrence.orEmpty()

    init {
        items.forEachIndexed { index, item ->
            val identity = stableMediaKey(item).toString()
            if (identity in first) {
                val indices = repeats.getOrPut(identity) { mutableListOf() }
                indices.add(index)
                occurrence[index] = indices.size
            } else {
                first[identity] = index
            }
        }
    }

    fun gridKey(index: Int): Any {
        val item = items.getOrNull(index) ?: return index
        return "${occurrence[index] ?: 0}:${stableMediaKey(item)}"
    }

    fun gridIndex(key: Any): Int {
        if (key !is String) return -1
        val ordinal = key.substringBefore(':').toIntOrNull() ?: return -1
        val identity = key.substringAfter(':')
        return position(identity, ordinal) ?: -1
    }

    private fun position(identity: String, ordinal: Int) =
        if (ordinal == 0) first[identity] else repeats[identity]?.getOrNull(ordinal - 1)

    fun indexOf(item: Any, oldIndex: Int = -1): Int? {
        val key = stableMediaKey(item)
        val identity = key.toString()
        val index = position(identity, previousOccurrence[oldIndex] ?: 0) ?: return null
        // Different media types can have the same string representation.
        if (stableMediaKey(items[index]) == key) return index
        return repeats[identity]?.firstOrNull { stableMediaKey(items[it]) == key }
    }

    // A deleted directory commonly leaves one gap. Keep only the old bounds
    // and the new position of the next survivor, never removed paths or models.
    private class Gap(val start: Int, val endExclusive: Int, val successor: Int)
    private val gaps = buildList<Gap> {
        var start = -1
        var wrap: Int? = null
        previous.forEachIndexed { index, item ->
            val position = this@PlaybackListIndex.indexOf(item, index)
            if (position == null) {
                if (start < 0) start = index
            } else {
                if (wrap == null) wrap = position
                if (start >= 0) add(Gap(start, index, position))
                start = -1
            }
        }
        if (start >= 0) add(Gap(start, previous.size, wrap ?: 0))
    }

    fun successor(previousIndex: Int): Int? {
        val gap = gaps.binarySearch {
            when {
                it.endExclusive <= previousIndex -> -1
                it.start > previousIndex -> 1
                else -> 0
            }
        }
        return gaps.getOrNull(gap)?.successor
    }
}
