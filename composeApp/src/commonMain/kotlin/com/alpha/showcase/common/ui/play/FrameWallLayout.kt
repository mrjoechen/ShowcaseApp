package com.alpha.showcase.common.ui.play

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.alpha.showcase.common.ui.play.flip.FlipAxis
import com.alpha.showcase.common.ui.play.flip.FlippableContent
import kotlinx.coroutines.delay
import kotlin.random.Random.Default.nextBoolean
import kotlin.random.Random.Default.nextInt


@Composable
fun FrameWallLayout(
    row: Int,
    column: Int,
    pagingItems: PagingPlayItems,
    random: Boolean = false,
    duration: Long = DEFAULT_PERIOD,
    fitSize: Boolean = false
) {

    val gridSize = row * column
    val slots = rememberPlaybackSlots(pagingItems, gridSize)
    val currentShowFrameList = slots.items

    val mediaStates = rememberMediaItemStateStore(fitSize)
    Column {
        repeat(row) { i ->
            Row(modifier = Modifier.weight(1f / row)) {
                repeat(column) { j ->
                    Column(modifier = Modifier.weight(1f / column)) {
                        FlippableContent(
                            currentShowFrameList[i * column + j],
                            axis = if (kotlin.random.Random.nextBoolean()) FlipAxis.Vertical else FlipAxis.Horizontal
                        ){
                            PagerItem(
                                state = mediaStates.get(i * column + j, it, fitSize),
                                modifier = Modifier.padding(2.dp),
                                active = it == currentShowFrameList[i * column + j],
                                readMetadata = false,
                            )
                        }
                    }
                }
            }
        }
    }

    rememberImagePlaybackProgress(duration, owner = slots, current = {
        val states = currentShowFrameList.mapIndexed { index, item -> mediaStates.get(index, item, fitSize) }
        ImagePlaybackFrame(slots.step to states, states.all { it.ready },
            enabled = states.isNotEmpty() && pagingItems.size > 0)
    }) {
        val failed = currentShowFrameList.indices.filter {
            !mediaStates.get(it, currentShowFrameList[it], fitSize).ready
        }
        val firstColumn = if (column > 0) nextInt(column) else 0
        val indices = failed.ifEmpty {
            List(row) { (column * it + (firstColumn + it) % column) % currentShowFrameList.size }
        }
        // Keep the diagonal transition for a loaded grid; timed-out slots are replaced first.
        val generation = pagingItems.generation
        for (index in indices) {
            // A refresh may have already filled the next cell during the delay.
            if (pagingItems.isEmpty || pagingItems.generation != generation) break
            slots.advance(index)
            delay(800)
        }
    }
}

fun getRandomIntNoRe(bound: Int, candi: Int?): Int {
    require(bound > 0)
    if (bound == 1) return 0
    if (candi == null || candi !in 0 until bound) return nextInt(bound)
    val selected = nextInt(bound - 1)
    return if (selected >= candi) selected + 1 else selected
}

