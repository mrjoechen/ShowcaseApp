package com.alpha.showcase.common.ui.play

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_FADE
import com.alpha.showcase.common.ui.view.DataNotFoundAnim
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
fun FadeLayout(
    pagingItems: PagingPlayItems,
    fitSize: Boolean = false,
    switchDuration: Long = DEFAULT_PERIOD * 2,
    showProgress: Boolean = true,
    showContentInfo: Boolean? = null
) {

    if (pagingItems.size > 0) {
        val slots = rememberPlaybackSlots(pagingItems)
        var showOpButton by remember { mutableStateOf(false) }
        LaunchedEffect(showOpButton) {
            if (showOpButton) {
                delay(5000)
                showOpButton = false
            }
        }
        val draggableState = rememberDraggableState {}
        val targetState = slots.items.first()
        val mediaState = rememberMediaItemState(targetState, fitSize)
        val overlays = MediaOverlayConfig.forStyle(SHOWCASE_MODE_FADE)
        var summaryVisible by remember { mutableStateOf(true) }
        var previousMediaState by remember { mutableStateOf(mediaState) }
        LaunchedEffect(mediaState) {
            if (previousMediaState !== mediaState) {
                previousMediaState = mediaState
                summaryVisible = false
                delay(3_100)
                summaryVisible = true
            }
        }
        val progress = rememberImagePlaybackProgress(switchDuration, current = {
            ImagePlaybackFrame(slots.step to mediaState, mediaState.ready,
                enabled = pagingItems.size > 1 && !mediaState.data.isVideo())
        }) {
            val size = pagingItems.size
            if (size > 1) slots.advance()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .playbackArrowKeys { direction ->
                    val size = pagingItems.size
                    if (size > 0) slots.index = (slots.index + direction).coerceIn(0, size - 1)
                }
                .mediaActivity {
                    showOpButton = true
                    mediaState.interact(overlays)
                }
                .draggable(
                    state = draggableState,
                    orientation = androidx.compose.foundation.gestures.Orientation.Horizontal,
                    onDragStopped = {
                        val size = pagingItems.size
                        if (size > 0 && abs(it) > 50f) {
                            slots.index = if (it < 0) {
                                (slots.index + 1 + size) % size
                            } else {
                                if (slots.index <= 0) 0 else (slots.index - 1 + size) % size
                            }
                        }
                    })
        ) {
            Crossfade(
                targetState = mediaState,
                animationSpec = tween(durationMillis = 3000),
                label = "fade anim"
            ) { entry ->
                PagerItem(
                    state = entry,
                    modifier = rememberKenBurnsModifier(entry, SHOWCASE_MODE_FADE),
                    active = entry === mediaState,
                    onInteraction = { entry.interact(overlays, it) },
                ) {
                    if (entry === mediaState) {
                        val size = pagingItems.size
                        if (size > 0 && targetState.isVideo()) {
                            slots.index = (slots.index + 1) % size
                        }
                    }
                }
            }
            MediaOverlayTransition(
                mediaState,
                SHOWCASE_MODE_FADE,
                showContentInfo,
                summaryVisible = summaryVisible,
            )
            ChangePage(
                show = showOpButton,
                canScrollForward = slots.index < pagingItems.size - 1,
                canScrollBackward = slots.index > 0,
                onForward = {
                    if (slots.index < pagingItems.size - 1) slots.index += 1
                },
                onBackward = {
                    if (pagingItems.size > 0 && slots.index > 0) slots.index -= 1
                },
            )
            val progressDuration = switchDuration.takeIf { it > 0 } ?: DEFAULT_PERIOD
            androidx.compose.runtime.key(mediaState, switchDuration) {
                PlaybackProgressBar(
                    elapsedMillis = { progress.value * progressDuration },
                    durationMillis = progressDuration,
                    visible = showProgress && !targetState.isVideo(),
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    } else {
        DataNotFoundAnim()
    }
}
