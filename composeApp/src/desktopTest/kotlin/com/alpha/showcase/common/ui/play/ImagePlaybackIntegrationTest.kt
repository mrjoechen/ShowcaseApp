package com.alpha.showcase.common.ui.play

import LocalImageLoader
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import com.alpha.showcase.common.ui.settings.Settings
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.skia.Bitmap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ImagePlaybackIntegrationTest {
    private fun withSquareRefresh(
        before: IntRange,
        after: IntRange,
        timeoutMillis: Long = 30_000L,
        check: ComposeUiTest.(PagingPlayItems) -> Unit,
    ) = runDesktopComposeUiTest {
        fun photos(indices: IntRange) = indices.map { "https://slow.test/$it.jpg" }
        val initial = photos(before)
        val loader = stallingLoader(CopyOnWriteArrayList())
        lateinit var items: PagingPlayItems
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                items = remember { PagingPlayItems(initial.size, initial, coroutineScope = scope,
                    loadPage = { _, _ -> photos(after) }) }
                CompositionLocalProvider(LocalImageLoader provides loader,
                    LocalImagePlaybackConfig provides ImagePlaybackConfig(loadTimeoutMillis = timeoutMillis)) {
                    SquareScreen(items, Settings.SquareMode(transitionDuration = 1500))
                }
            }
            mainClock.advanceTimeBy(100)
            check(items)
        } finally { loader.shutdown() }
    }

    private fun ComposeUiTest.cellBounds() =
        onAllNodes(hasClickAction()).fetchSemanticsNodes().map { it.boundsInRoot }

    @Test fun squareFollowsTheLastPhotoIntoANewColumnAfterInsertion() = withSquareRefresh(1..5, 0..5) { items ->
        val center = cellBounds().maxBy { it.width * it.height }.center
        runOnIdle { items.refresh(6) }
        mainClock.advanceTimeBy(500)
        assertEquals(6, items.size)
        assertEquals(center.x, cellBounds().maxOf { it.center.x }, 2f)
    }

    @Test fun squareFinishesTheUsersMoveWhenAnUnrelatedPhotoIsAppended() = withSquareRefresh(1..8, 1..9) { items ->
        val initial = cellBounds()
        val center = initial.maxBy { it.width * it.height }.center
        val right = initial.indices.first {
            initial[it].center.x > center.x && kotlin.math.abs(initial[it].center.y - center.y) < 2
        }
        onAllNodes(hasClickAction())[right].performSemanticsAction(SemanticsActions.OnClick)
        mainClock.advanceTimeBy(300)
        runOnIdle { items.refresh(9) }
        mainClock.advanceTimeBy(2200)
        assertEquals(9, items.size)
        assertEquals(center.x, cellBounds().maxOf { it.center.x }, 2f)
    }

    @Test fun squareCancelsMotionToRemovedCellWithSameColumnCount() = withSquareRefresh(1..9, 1..5) { items ->
        val initial = cellBounds()
        assertEquals(9, initial.size)
        // Semantics order follows z-index, so locate the target by its coordinates.
        val bottomRight = initial.indices.maxBy { initial[it].center.run { x + y } }
        val center = initial.maxBy { it.width * it.height }
        onAllNodes(hasClickAction())[bottomRight].performSemanticsAction(SemanticsActions.OnClick)
        mainClock.advanceTimeBy(300)
        assertTrue(center !in cellBounds(), "The transition must be underway")
        runOnIdle { items.refresh(5) }
        mainClock.advanceTimeBy(2200)
        val remaining = cellBounds()
        assertEquals(5, remaining.size)
        assertTrue(center in remaining, "A surviving cell must remain centered after the target was removed")
    }

    @Test fun squareContinuesAfterRefreshCancelsAnAutomaticTransition() =
        withSquareRefresh(1..4, 1..5, timeoutMillis = 300) { items ->
            val initial = cellBounds()
            mainClock.advanceTimeBy(600)
            assertTrue(cellBounds() != initial, "The automatic transition must be underway")
            // The fifth photo changes the column count, cancelling the in-flight transition.
            runOnIdle { items.refresh(5) }
            mainClock.advanceTimeBy(100)
            val centered = cellBounds()
            mainClock.advanceTimeBy(600)
            assertTrue(cellBounds() != centered, "The timer must schedule a new transition after cancellation")
        }

    @Test fun waterfallAppliesOneScrollCorrectionForOneInsertedRow() = runDesktopComposeUiTest {
        val photos = (1..40).map { "https://slow.test/$it.jpg" }
        val updated = listOf("https://slow.test/a.jpg", "https://slow.test/b.jpg") + photos
        val loader = stallingLoader(CopyOnWriteArrayList())
        lateinit var items: PagingPlayItems
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                items = remember { PagingPlayItems(photos.size, photos, coroutineScope = scope,
                    loadPage = { _, _ -> updated }) }
                CompositionLocalProvider(LocalImageLoader provides loader) {
                    WaterfallScreen(items, Settings.WaterfallMode(laneCount = 2), parentActive = false)
                }
            }
            mainClock.advanceTimeBy(100)
            val grid = onNode(hasScrollToIndexAction())
            fun scroll() = grid.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            grid.performScrollToIndex(4)
            mainClock.advanceTimeBy(200)
            val expected = scroll()
            grid.performScrollToIndex(2)
            mainClock.advanceTimeBy(200)
            assertTrue(scroll() < expected)
            runOnIdle { items.refresh(updated.size) }
            mainClock.advanceTimeBy(500)
            assertEquals(expected, scroll())
        } finally { loader.shutdown() }
    }

    @Test fun slideKeepsVisiblePhotoOnSameCountRefresh() = assertRefreshKeepsPhotos {
        SlideImagePager(it, showProgress = false)
    }

    @Test fun verticalSlideKeepsVisiblePhotoOnSameCountRefresh() = assertRefreshKeepsPhotos {
        SlideImagePager(it, vertical = true, showProgress = false)
    }

    @Test fun cubeKeepsVisiblePhotoOnSameCountRefresh() = assertRefreshKeepsPhotos {
        CubePager(5000L, it, fitSize = false, showProgress = false)
    }

    @Test fun fadeKeepsVisiblePhotoOnSameCountRefresh() = assertRefreshKeepsPhotos {
        FadeLayout(it, showProgress = false)
    }

    @Test fun calendarKeepsVisiblePhotoOnSameCountRefresh() = assertRefreshKeepsPhotos {
        CalenderPlay(autoPlay = false, duration = 5000, sortRule = 1, pagingItems = it)
    }

    @Test fun frameWallKeepsVisiblePhotosOnSameCountRefresh() = assertRefreshKeepsPhotos(2) {
        FrameWallLayout(row = 1, column = 2, pagingItems = it)
    }

    @Test fun bentoKeepsVisiblePhotosOnSameCountRefresh() = assertRefreshKeepsPhotos(5) {
        BentoPlay(style = 4, pagingItems = it)
    }

    @Test fun squareDoesNotReloadSurvivingPhotosWhenTheirIndicesChange() = assertGridKeepsPhotos {
        SquareScreen(it, Settings.SquareMode())
    }

    @Test fun waterfallDoesNotReloadSurvivingPhotosWhenTheirIndicesChange() = assertGridKeepsPhotos {
        WaterfallScreen(it, Settings.WaterfallMode(laneCount = 4), parentActive = false)
    }

    private fun assertGridKeepsPhotos(render: @Composable (PagingPlayItems) -> Unit) = runDesktopComposeUiTest {
        val loaderRequests = CopyOnWriteArrayList<String>()
        val loader = stallingLoader(loaderRequests)
        val photos = (1..4).map { "https://slow.test/$it.jpg" }
        val added = "https://slow.test/0.jpg"
        val updated = listOf(added) + photos.dropLast(1)
        lateinit var items: PagingPlayItems
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                items = remember { PagingPlayItems(photos.size, photos, coroutineScope = scope,
                    loadPage = { _, _ -> updated }) }
                CompositionLocalProvider(LocalImageLoader provides loader) { render(items) }
            }
            waitUntil(timeoutMillis = 5000) { mainClock.advanceTimeByFrame(); loaderRequests.containsAll(photos) }
            runOnIdle { items.refresh(updated.size) }
            waitUntil(timeoutMillis = 5000) { mainClock.advanceTimeByFrame(); added in loaderRequests }
            mainClock.advanceTimeBy(500)
            waitForIdle()
            assertEquals((photos + added).sorted(), loaderRequests.sorted())
        } finally { loader.shutdown() }
    }

    @Test fun frameWallDoesNotReplaceADeletedCellsSuccessorDuringTheSameTransition() = runDesktopComposeUiTest {
        val requests = CopyOnWriteArrayList<String>()
        val loader = stallingLoader(requests)
        val photos = (1..5).map { "https://slow.test/$it.jpg" }
        lateinit var items: PagingPlayItems
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                items = remember { PagingPlayItems(photos.size, photos, coroutineScope = scope,
                    loadPage = { _, _ -> photos - photos[1] }) }
                CompositionLocalProvider(LocalImageLoader provides loader,
                    LocalImagePlaybackConfig provides ImagePlaybackConfig(loadTimeoutMillis = 2000)) {
                    FrameWallLayout(row = 2, column = 1, pagingItems = items)
                }
            }
            mainClock.advanceTimeBy(2550)
            waitUntil(timeoutMillis = 5000) { photos[2] in requests }
            runOnIdle { items.refresh(4) }
            mainClock.advanceTimeBy(1300)
            waitUntil(timeoutMillis = 5000) { photos[3] in requests }
            assertTrue(photos[4] !in requests, "The replacement needs its own display interval")
        } finally { loader.shutdown() }
    }

    private fun assertRefreshKeepsPhotos(
        visibleCount: Int = 1,
        render: @Composable (PagingPlayItems) -> Unit,
    ) = runDesktopComposeUiTest {
        val requests = CopyOnWriteArrayList<String>()
        val loader = stallingLoader(requests)
        val photos = (1..8).map { "https://slow.test/$it.jpg" }
        val updated = listOf("https://slow.test/0.jpg") + photos.dropLast(1)
        lateinit var items: PagingPlayItems
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                items = remember { PagingPlayItems(photos.size, photos, coroutineScope = scope,
                    loadPage = { _, _ -> updated }) }
                CompositionLocalProvider(LocalImageLoader provides loader) { render(items) }
            }
            waitUntil(timeoutMillis = 10_000) {
                mainClock.advanceTimeByFrame()
                requests.distinct().size == visibleCount
            }
            val before = requests.toList()
            runOnIdle { items.refresh(updated.size) }
            mainClock.advanceTimeBy(4000)
            waitForIdle()
            assertEquals(1, items.generation)
            assertEquals(before, requests.toList(), "Moving an existing photo must not restart its request")
        } finally { loader.shutdown() }
    }

    @Test fun successfulSlowLoadGetsItsOwnDisplayIntervalBeforeNextRequest() = runDesktopComposeUiTest {
        val requests = CopyOnWriteArrayList<String>()
        val completed = AtomicInteger()
        val finishDownload = CompletableDeferred<Unit>()
        val bitmap = Bitmap().apply { allocN32Pixels(16, 16) }
        val first = "https://slow.test/first.jpg"
        val second = "https://slow.test/second.jpg"
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE).components {
            add(Fetcher.Factory<Uri> { data, _, _ ->
                object : Fetcher {
                    override suspend fun fetch(): FetchResult {
                        requests += data.toString()
                        if (data.toString() != first) awaitCancellation()
                        finishDownload.await()
                        completed.incrementAndGet()
                        return ImageFetchResult(bitmap.asImage(), isSampled = false, dataSource = DataSource.NETWORK)
                    }
                }
            })
        }.build()
        try {
            mainClock.autoAdvance = false
            setContent {
                DisposableEffect(Unit) { onDispose { bitmap.close() } }
                val scope = rememberCoroutineScope()
                val items = remember { PagingPlayItems.fromList(listOf(first, second), scope) }
                CompositionLocalProvider(LocalImageLoader provides loader) {
                    FadeLayout(items, switchDuration = 3000, showProgress = false)
                }
            }
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); requests.isNotEmpty() }
            mainClock.advanceTimeBy(5000)
            assertEquals(listOf(first), requests.distinct())
            finishDownload.complete(Unit)
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); completed.get() > 0 }
            mainClock.advanceTimeBy(2000)
            assertEquals(listOf(first), requests.distinct(), "Download time must not carry over into display time")
            mainClock.advanceTimeBy(2000)
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); second in requests }
        } finally { loader.shutdown() }
    }

    @Test fun configuredTimeoutSkipsFailedImageWithProgressVisible() = assertFadeTimeout(showProgress = true)
    @Test fun configuredTimeoutSkipsFailedImageWithProgressHidden() = assertFadeTimeout(showProgress = false)

    private fun assertFadeTimeout(showProgress: Boolean) = runDesktopComposeUiTest {
        val requests = CopyOnWriteArrayList<String>()
        val loader = stallingLoader(requests)
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                val items = remember { PagingPlayItems.fromList(listOf("https://slow.test/a.jpg", "https://slow.test/b.jpg"), scope) }
                CompositionLocalProvider(LocalImageLoader provides loader,
                    LocalImagePlaybackConfig provides ImagePlaybackConfig(loadTimeoutMillis = 1200)) {
                    FadeLayout(items, switchDuration = 10_000, showProgress = showProgress)
                }
            }
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); requests.isNotEmpty() }
            mainClock.advanceTimeBy(500)
            assertEquals(1, requests.distinct().size)
            mainClock.advanceTimeBy(1000)
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); requests.distinct().size == 2 }
        } finally { loader.shutdown() }
    }

    @Test fun frameWallWaitsForLoadAndReplacesTimedOutSlot() = runDesktopComposeUiTest {
        val requests = CopyOnWriteArrayList<String>()
        val loader = stallingLoader(requests)
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                val items = remember { PagingPlayItems.fromList(listOf("https://slow.test/a.jpg", "https://slow.test/b.jpg"), scope) }
                CompositionLocalProvider(LocalImageLoader provides loader,
                    LocalImagePlaybackConfig provides ImagePlaybackConfig(loadTimeoutMillis = 1200)) {
                    FrameWallLayout(row = 1, column = 1, pagingItems = items, duration = 10_000)
                }
            }
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); requests.isNotEmpty() }
            mainClock.advanceTimeBy(500)
            assertEquals(1, requests.distinct().size)
            mainClock.advanceTimeBy(2500)
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); requests.distinct().size == 2 }
        } finally { loader.shutdown() }
    }

    @Test fun interruptedTransitionDoesNotPermanentlyStopAutoPlay() = runDesktopComposeUiTest {
        var attempts = 0
        mainClock.autoAdvance = false
        setContent {
            rememberImagePlaybackProgress(500, current = { ImagePlaybackFrame("A", true) }) {
                attempts++
                if (attempts == 1) throw CancellationException("User interrupted animation")
            }
        }
        mainClock.advanceTimeBy(1500)
        runOnIdle { assertEquals(2, attempts) }
    }

    @Test fun inactivePlaybackDoesNotTimeoutUntilItBecomesActiveAgain() = runDesktopComposeUiTest {
        var active by mutableStateOf(false)
        var attempts = 0
        mainClock.autoAdvance = false
        setContent {
            CompositionLocalProvider(LocalPlaybackActive provides active,
                LocalImagePlaybackConfig provides ImagePlaybackConfig(loadTimeoutMillis = 1000)) {
                rememberImagePlaybackProgress(500, current = { ImagePlaybackFrame("A", false) }) { attempts++ }
            }
        }
        mainClock.advanceTimeBy(5000)
        runOnIdle { assertEquals(0, attempts); active = true }
        mainClock.advanceTimeBy(500)
        runOnIdle { assertEquals(0, attempts) }
        mainClock.advanceTimeBy(1000)
        runOnIdle { assertEquals(1, attempts) }
    }

    @Test fun fadeWithoutProgressMustNotSwitchWhileCurrentImageIsStillLoading() = runDesktopComposeUiTest {
        val requests = CopyOnWriteArrayList<String>()
        val loader = stallingLoader(requests)
        val first = "https://slow.test/first.jpg"
        val second = "https://slow.test/second.jpg"
        try {
            mainClock.autoAdvance = false
            setContent {
                val scope = rememberCoroutineScope()
                val items = remember { PagingPlayItems.fromList(listOf(first, second), scope) }
                CompositionLocalProvider(LocalImageLoader provides loader) {
                    FadeLayout(items, switchDuration = 500, showProgress = false)
                }
            }
            waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeByFrame(); requests.isNotEmpty() }
            mainClock.advanceTimeBy(2_000)
            waitForIdle()
            assertEquals(listOf(first), requests.distinct(), "Loading must not consume the display interval")
        } finally { loader.shutdown() }
    }

    private fun stallingLoader(requests: MutableList<String>) =
        ImageLoader.Builder(PlatformContext.INSTANCE).components {
            add(Fetcher.Factory<Uri> { data, _, _ ->
                object : Fetcher {
                    override suspend fun fetch(): FetchResult {
                        requests += data.toString()
                        awaitCancellation()
                    }
                }
            })
        }.build()
}
