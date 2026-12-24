package com.alpha.showcase.common.ui.play

import androidx.compose.foundation.layout.safeDrawingPadding
import com.alpha.showcase.common.ui.ai.AiPlaybackContext
import com.alpha.showcase.common.ui.ai.isAiSummaryEnabled
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.alpha.showcase.common.components.ScreenControlEffect
import com.alpha.showcase.common.networkfile.storage.remote.RcloneRemoteApi
import com.alpha.showcase.common.networkfile.storage.remote.RemoteApi
import com.alpha.showcase.common.ui.celebration.FestivalOverlay
import com.alpha.showcase.common.ui.confetti.ConfettiType
import com.alpha.showcase.common.ui.confetti.LocalConfettiTrigger
import com.alpha.showcase.common.ui.confetti.ScopedConfettiHost
import com.alpha.showcase.common.ui.play.flip.FlipPager
import com.alpha.showcase.common.ui.play.flip.FlipPagerOrientation
import com.alpha.showcase.common.ui.settings.DEFAULT_DISPLAY_ROTATION
import com.alpha.showcase.common.ui.settings.Settings
import com.alpha.showcase.common.ui.settings.DisplayMode
import com.alpha.showcase.common.ui.settings.FrameWallMode
import com.alpha.showcase.common.ui.settings.Orientation
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_BENTO
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_CALENDER
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_FADE
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_FRAME_WALL
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_SLIDE
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_SQUARE
import com.alpha.showcase.common.ui.settings.SHOWCASE_MODE_WATERFALL
import com.alpha.showcase.common.ui.settings.SlideEffect
import com.alpha.showcase.common.ui.settings.effectiveSlideEffect
import com.alpha.showcase.common.ui.play.fold.isDuoFoldAvailable
import com.alpha.showcase.common.ui.settings.SettingsViewModel
import com.alpha.showcase.common.ui.settings.getInterval
import com.alpha.showcase.common.ui.view.BackKeyHandler
import com.alpha.showcase.common.ui.view.DataNotFoundAnim
import com.alpha.showcase.common.ui.view.CircleLoadingIndicator
import com.alpha.showcase.common.ui.vm.UiState
import com.alpha.showcase.common.ui.vm.succeeded
import com.alpha.showcase.common.utils.Log
import com.alpha.showcase.common.utils.ToastUtil
import getScreenFeature
import getPlatform
import isDesktop
import isMobile
import isWeb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import com.alpha.showcase.common.ui.view.ContainedLoadingIndicator
import isIos
import isIpad
import kotlin.coroutines.cancellation.CancellationException
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import showcaseapp.composeapp.generated.resources.Res
import showcaseapp.composeapp.generated.resources.close
import showcaseapp.composeapp.generated.resources.the_number_of_files_may_be_too_large_please_wait


const val LOADING_WARNING_TIME = 5000L
const val DEFAULT_PERIOD = 5000L

private class PagingSessionLoadFailure(
    val originalFailure: Exception,
) : Throwable()

/**
 * Owns the initial load and every paging child launched into [load]'s scope for
 * exactly one source/settings session. The successful load result is published,
 * its one-shot warning is cancelled, and the scope then remains alive until the
 * keyed Compose effect is cancelled.
 */
internal suspend fun <T> runPagingSession(
    warningDelayMillis: Long,
    shouldWarn: Boolean,
    load: suspend (CoroutineScope) -> T,
    onLoaded: (T) -> Unit,
    onWarning: suspend () -> Unit,
): Nothing {
    try {
        supervisorScope {
            require(warningDelayMillis >= 0L) { "warningDelayMillis must not be negative" }
            val sessionScope = this
            val loadJob = async {
                try {
                    Result.success(load(sessionScope))
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
            val warningJob = launch {
                delay(warningDelayMillis)
                if (shouldWarn && loadJob.isActive) onWarning()
            }

            val loadResult = loadJob.await()
            val loadFailure = loadResult.exceptionOrNull()
            if (loadFailure != null) {
                throw PagingSessionLoadFailure(loadFailure as Exception)
            }
            onLoaded(loadResult.getOrThrow())
            warningJob.cancelAndJoin()
            awaitCancellation()
        }
    } catch (failure: PagingSessionLoadFailure) {
        throw failure.originalFailure
    }
}

@Composable
fun PlayPage(
    remoteApi: RemoteApi,
    onLoadSuccess: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    val latestOnLoadSuccess by rememberUpdatedState(onLoadSuccess)

    val closeButtonVisibility = rememberCloseButtonVisibilityState()

    var loadComplete by remember { mutableStateOf(false) }

    val settingsState by SettingsViewModel.settingsFlow.collectAsState()
    val generalPreferenceState by SettingsViewModel.generalPreferenceFlow.collectAsState()
    val displayRotation = (generalPreferenceState as? UiState.Content)?.data?.displayRotation
        ?: DEFAULT_DISPLAY_ROTATION

    val screenFeature = remember(remoteApi) {
        getScreenFeature()
    }

    val playbackVisible = rememberPlaybackActive()
    val latestPlaybackVisible by rememberUpdatedState(playbackVisible)
    val autoFullscreen = playFullScreenEnabled(settingsState) && playbackVisible

    ScreenControlEffect(
        screenFeature = screenFeature,
        keepScreenOn = playbackVisible && shouldKeepScreenOnDuringPlayback(
            isDesktop = isDesktop(),
            autoFullscreen = autoFullscreen,
            isWeb = isWeb(),
        ),
        fullScreen = playbackVisible && (isMobile() || autoFullscreen),
    )

    BackKeyHandler(
        onBack = onBack
    ) {
        Surface(Modifier.pointerInput(closeButtonVisibility) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.isNotEmpty() && (isDesktop() || isWeb() || isIpad() || isIos())) {
                        closeButtonVisibility.onInteraction()
                    }
                }
            }
        }) {
            var pagingState: UiState<PagingPlayItems> by remember(remoteApi) {
                mutableStateOf(UiState.Loading)
            }
            var retryAttempt by remember(remoteApi) { mutableStateOf(0) }
            var consecutiveFailures by remember(remoteApi) { mutableStateOf(0) }

            LaunchedEffect(remoteApi, settingsState, retryAttempt) {
                pagingState = UiState.Loading
                val settings = (settingsState as? UiState.Content)?.data ?: return@LaunchedEffect

                if (remoteApi is com.alpha.showcase.common.networkfile.storage.remote.Local ||
                    remoteApi is com.alpha.showcase.common.networkfile.storage.remote.GallerySource) {
                    getPlatform().preparePhotoLocationAccess()
                }

                try {
                    runPagingSession(
                        warningDelayMillis = LOADING_WARNING_TIME,
                        shouldWarn = remoteApi is RcloneRemoteApi,
                        load = { sessionScope ->
                            PlayViewModel.getPagedImageFileInfo(
                                remoteApi,
                                settings.recursiveDirContent,
                                settings.supportVideo && supportsVideoForShowcaseMode(settings.showcaseMode),
                                settings.sortRule,
                                sessionScope,
                                isPlaybackActive = { latestPlaybackVisible },
                            )
                        },
                        onLoaded = { state ->
                            pagingState = state
                            if (state is UiState.Content && state.data.size > 0) {
                                consecutiveFailures = 0
                                latestOnLoadSuccess()
                            } else {
                                consecutiveFailures += 1
                            }
                        },
                        onWarning = {
                            ToastUtil.toast(
                                getString(Res.string.the_number_of_files_may_be_too_large_please_wait)
                            )
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("PlayPage", "Failed to load source ${remoteApi.name}: ${e.message}")
                    consecutiveFailures += 1
                    pagingState = UiState.Error(e.message ?: "Failed to load source")
                }
            }

            val shouldAutoRetry = pagingState is UiState.Error ||
                (pagingState is UiState.Content && (pagingState as UiState.Content<PagingPlayItems>).data.size == 0)
            LaunchedEffect(shouldAutoRetry, retryAttempt, playbackVisible) {
                if (shouldAutoRetry && playbackVisible) {
                    val backoffMs = when {
                        consecutiveFailures <= 1 -> 10_000L
                        consecutiveFailures == 2 -> 15_000L
                        else -> 30_000L
                    }
                    Log.w(
                        "PlayPage",
                        "Source ${remoteApi.name} failed or empty (attempt=$consecutiveFailures), retrying in ${backoffMs}ms",
                    )
                    delay(backoffMs)
                    retryAttempt += 1
                }
            }

            pagingState.let {
                when (it) {
                    is UiState.Error -> {
                        Box(modifier = Modifier.fillMaxSize()) {
                            DataNotFoundAnim(it.msg ?: "")
                        }
                    }

                    UiState.Loading -> ContainedLoadingIndicator()
                    is UiState.Content -> {
                        if (pagingState.succeeded && settingsState.succeeded) {
                            val settings = (settingsState as UiState.Content).data
                            if (it.data.size > 0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .rotateLayout(displayRotation)
                                ) {
                                    MainPlayContentPage(it.data, settings)
                                }
                                loadComplete = true
                            } else {
                                DataNotFoundAnim()
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(closeButtonVisibility.isVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.safeDrawingPadding().align(Alignment.TopCenter)){
            IconButton(
                onClick = onBack,
                modifier = Modifier.padding(30.dp).focusable().background(Color.Gray.copy(0.5f), shape = CircleShape)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(Res.string.close),
                    tint = Color.Black.copy(0.5f)
                )
            }
        }
    }

}

private fun Modifier.rotateLayout(degrees: Int): Modifier {
    val normalized = ((degrees % 360) + 360) % 360
    if (normalized == 0) return this
    val swapAxes = normalized == 90 || normalized == 270
    return this.layout { measurable, constraints ->
        val childConstraints = if (swapAxes) {
            Constraints(
                minWidth = constraints.minHeight,
                maxWidth = constraints.maxHeight,
                minHeight = constraints.minWidth,
                maxHeight = constraints.maxWidth,
            )
        } else {
            constraints
        }
        val placeable = measurable.measure(childConstraints)
        val layoutWidth = if (swapAxes) placeable.height else placeable.width
        val layoutHeight = if (swapAxes) placeable.width else placeable.height
        layout(layoutWidth, layoutHeight) {
            placeable.placeWithLayer(
                x = (layoutWidth - placeable.width) / 2,
                y = (layoutHeight - placeable.height) / 2,
            ) {
                rotationZ = normalized.toFloat()
            }
        }
    }
}

internal fun playFullScreenEnabled(settingsState: UiState<Settings>): Boolean =
    (settingsState as? UiState.Content)?.data?.autoFullScreen == true


@Composable
fun MainPlayContentPage(
    pagingItems: PagingPlayItems,
    settings: Settings,
    parentActive: Boolean = true,
    editMode: Boolean = false
) {
    val timeCardScope = rememberCoroutineScope()
    val timeCardVisibility = remember { TimeCardVisibilityState(timeCardScope) }

    val playbackActive = rememberPlaybackActive() && parentActive && !editMode
    androidx.compose.runtime.CompositionLocalProvider(
        LocalPlaybackActive provides playbackActive,
        LocalVideoMuted provides settings.muteVideo,
        LocalSlideshowInterval provides when (settings.showcaseMode) {
            SHOWCASE_MODE_SLIDE -> getInterval(settings.slideMode.intervalTimeUnit, settings.slideMode.intervalTime)
            SHOWCASE_MODE_FADE -> getInterval(settings.fadeMode.intervalTimeUnit, settings.fadeMode.intervalTime)
            SHOWCASE_MODE_CALENDER -> getInterval(settings.calenderMode.intervalTimeUnit, settings.calenderMode.intervalTime)
            SHOWCASE_MODE_FRAME_WALL -> settings.frameWallMode.interval * 1000L
            SHOWCASE_MODE_BENTO -> settings.bentoMode.interval * 1000L
            else -> getInterval(settings.slideMode.intervalTimeUnit, settings.slideMode.intervalTime)
        },
    ) {
    AiPlaybackContext(settings, playbackActive) {
            Surface(Modifier.pointerInput(timeCardVisibility) {
                awaitPointerEventScope {
                    while (true) {
                        // Observe before child gestures, without consuming their input.
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.pressed || it.previousPressed }) {
                            timeCardVisibility.onTouch(isPressed = event.changes.any { it.pressed })
                        }
                    }
                }
            }) {
                if (pagingItems.size > 0) {
                    // A settings/source reload replaces the PagingPlayItems object, while
                    // an ordinary background refresh mutates the same object in place.
                    // Reset child pager/animation state only for the former: otherwise
                    // LaunchedEffect(Unit) and un-keyed remember blocks in a showcase mode
                    // can keep closures over the previous source and display stale media.
                    // In-place refreshes retain their controller state and stable anchor.
                    key(pagingItems) {
                        Box(modifier = Modifier.fillMaxSize()) {
                        when (settings.showcaseMode) {
                            SHOWCASE_MODE_SLIDE -> {
                                val switchDuration = getInterval(
                                    settings.slideMode.intervalTimeUnit,
                                    settings.slideMode.intervalTime
                                )

                                when (effectiveSlideEffect(settings.slideMode.effect, isDuoFoldAvailable()).value) {
                                    SlideEffect.Default.value -> {
                                        SlideImagePager(
                                            pagingItems = pagingItems,
                                            fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
                                            vertical = settings.slideMode.orientation == Orientation.Vertical.value,
                                            switchDuration = switchDuration,
                                            showProgress = settings.slideMode.showTimeProgressIndicator
                                        )
                                    }
                                    SlideEffect.Cube.value -> {
                                        CubePager(
                                            switchDuration,
                                            pagingItems,
                                            fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
                                            showProgress = settings.slideMode.showTimeProgressIndicator
                                        )
                                    }
                                    SlideEffect.Reveal.value -> {
                                        CircleRevealPager(
                                            switchDuration,
                                            pagingItems,
                                            fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
                                            showProgress = settings.slideMode.showTimeProgressIndicator
                                        )
                                    }

        //                        SlideEffect.Carousel.value -> {
        //                            CarouselPager(
        //                                switchDuration,
        //                                pagingItems,
        //                                fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
        //                            )
        //                        }

                                    SlideEffect.DuoFold.value -> {
                                        DuoFoldPager(
                                            data = pagingItems,
                                            interval = switchDuration,
                                            fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
                                            showProgress = settings.slideMode.showTimeProgressIndicator,
                                            retreatEnabled = settings.slideMode.duoFoldRetreat,
                                        )
                                    }
                                    SlideEffect.Flip.value -> {
                                        FlipPager(
                                            switchDuration,
                                            pagingItems,
                                            fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
                                            settings.slideMode.orientation == FlipPagerOrientation.Vertical.value,
                                            showProgress = settings.slideMode.showTimeProgressIndicator
                                        )
                                    }
                                }

                            }

                            SHOWCASE_MODE_FRAME_WALL -> {

                                settings.frameWallMode.let {

                                    if (it.frameStyle == FrameWallMode.FixSize.value) {
                                        FrameWallLayout(
                                            if (settings.frameWallMode.matrixSizeRow == 0) 2 else settings.frameWallMode.matrixSizeRow,
                                            if (settings.frameWallMode.matrixSizeColumn == 0) 2 else settings.frameWallMode.matrixSizeColumn,
                                            pagingItems = pagingItems,
                                            duration = it.interval * 1000L,
                                            fitSize = settings.frameWallMode.displayMode == DisplayMode.CenterCrop.value,
                                        )
                                    }
                                }
                            }

                            SHOWCASE_MODE_FADE -> {

                                FadeLayout(
                                    pagingItems = pagingItems,
                                    fitSize = settings.fadeMode.displayMode == DisplayMode.CenterCrop.value,
                                    switchDuration = getInterval(settings.fadeMode.intervalTimeUnit, settings.fadeMode.intervalTime),
                                    showProgress = settings.fadeMode.showTimeProgressIndicator
                                )
                            }

                            SHOWCASE_MODE_CALENDER -> {
                                CalenderPlay(
                                    autoPlay = settings.calenderMode.autoPlay,
                                    duration = getInterval(settings.calenderMode.intervalTimeUnit, settings.calenderMode.intervalTime),
                                    sortRule = settings.sortRule,
                                    pagingItems = pagingItems,
                                    fitSize = settings.calenderMode.displayMode == DisplayMode.CenterCrop.value,
                                    showTimeAndDate = settings.showTimeAndDate && timeCardVisibility.isVisible,
                                    avoidImageSummary = settings.isAiSummaryEnabled(),
                                )
                            }

                            SHOWCASE_MODE_BENTO -> {
                                BentoPlay(
                                    settings.bentoMode.bentoStyle,
                                    settings.bentoMode.interval * 1000L,
                                    pagingItems
                                )
                            }

                            SHOWCASE_MODE_SQUARE -> {
                                SquareScreen(
                                    pagingItems = pagingItems,
                                    squareMode = settings.squareMode,
                                    parentActive = playbackActive,
                                    editMode = editMode
                                )
                            }

                            SHOWCASE_MODE_WATERFALL -> {
                                WaterfallScreen(
                                    pagingItems = pagingItems,
                                    waterfallMode = settings.waterfallMode,
                                    parentActive = playbackActive,
                                    editMode = editMode
                                )
                            }

                            else -> {

                                SlideImagePager(
                                    pagingItems = pagingItems,
                                    fitSize = settings.slideMode.displayMode == DisplayMode.CenterCrop.value,
                                    vertical = settings.slideMode.orientation == Orientation.Vertical.value,
                                    switchDuration = getInterval(settings.slideMode.intervalTimeUnit, settings.slideMode.intervalTime),
                                    showProgress = settings.slideMode.showTimeProgressIndicator
                                )
                            }
                        }

                        FestivalOverlay(
                            modifier = Modifier.fillMaxSize()
                        )

        //                WeatherBackgroundLayer(
        //                    modifier = Modifier.fillMaxSize(),
        //                    alpha = 0.18f
        //                )

                        if (
                            settings.showTimeAndDate &&
                            timeCardVisibility.isVisible &&
                            settings.showcaseMode != SHOWCASE_MODE_CALENDER
                        ) {
                            TimeCard(avoidImageSummary = settings.isAiSummaryEnabled())
                        }
                        }
                    }
                }
            }
        }
    }
}
