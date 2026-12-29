package com.alpha.showcase.common.repo

import LocalImageLoader
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.alpha.showcase.common.networkfile.storage.remote.IMMICH_AUTH_TYPE_API_KEY
import com.alpha.showcase.common.networkfile.storage.remote.ImmichSource
import com.alpha.showcase.common.networkfile.util.RConfig
import com.alpha.showcase.common.ui.ext.buildImageRequest
import com.alpha.showcase.common.ui.ext.buildMediaImageRequest
import com.alpha.showcase.common.ui.play.MediaItemState
import com.alpha.showcase.common.ui.play.PagerItem
import com.alpha.showcase.common.ui.play.PagingPlayItems
import com.alpha.showcase.common.ui.play.PlayViewModel
import com.alpha.showcase.common.ui.play.mediaMetadataCache
import com.alpha.showcase.common.ui.vm.UiState
import com.sun.net.httpserver.HttpServer
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath
import kotlin.test.*

class ImmichPlaybackRefreshTest {
    private val context = PlatformContext.INSTANCE
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    private val loader = ImageLoader.Builder(context)
        .mediaMetadataCache(MemoryCache.Builder().maxSizeBytes(1024 * 1024).build()).build()
    private val model = PlayViewModel()
    private val requests = CopyOnWriteArrayList<String>()
    private val workers = Executors.newCachedThreadPool()
    private val imageStarted = CountDownLatch(1)
    private val respond = CountDownLatch(1)
    @Volatile private var pauseFirstImage = false
    @Volatile private var token = "first"
    @Volatile private var account = "one"
    @Volatile private var includeUserId = true
    @Volatile private var assets = listOf("a", "b")
    @Volatile private var checksum = "v1"
    @Volatile private var failListing = false
    @Volatile private var missingPreview = false

    @BeforeTest fun start() {
        RConfig.initEnCryptAndDecrypt({ it }, { it }, { it }, { it })
        val png = ByteArrayOutputStream().apply {
            ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", this)
        }.toByteArray()
        server.executor = workers
        server.createContext("/") { exchange ->
            exchange.use {
                val path = exchange.requestURI.path
                val auth = exchange.requestHeaders.getFirst("Authorization")
                val apiKey = exchange.requestHeaders.getFirst("x-api-key")
                val isImage = path.startsWith("/api/assets/")
                if (isImage) {
                    requests += auth ?: apiKey ?: "missing"
                    if (pauseFirstImage && requests.size == 1) {
                        imageStarted.countDown()
                        respond.await(10, TimeUnit.SECONDS)
                    }
                }
                if (path != "/api/auth/login" && auth != "Bearer $token" && apiKey != "api-key") {
                    exchange.sendResponseHeaders(401, -1)
                    return@use
                }
                if (isImage && missingPreview) {
                    exchange.sendResponseHeaders(404, -1)
                    return@use
                }
                val bytes = when (path) {
                    "/api/auth/login" -> if (includeUserId) {
                        """{"accessToken":"$token","userId":"$account"}""".toByteArray()
                    } else """{"accessToken":"$token"}""".toByteArray()
                    "/api/albums" -> "[${album(emptyList())}]".toByteArray()
                    "/api/albums/photos" -> {
                        if (failListing) {
                            exchange.sendResponseHeaders(503, -1)
                            return@use
                        }
                        album(assets).toByteArray()
                    }
                    else -> png
                }
                exchange.responseHeaders.add("Content-Type", if (isImage) "image/png" else "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
        server.start()
    }

    @AfterTest fun stop() {
        loader.shutdown()
        server.stop(0)
        workers.shutdownNow()
    }

    @Test fun requestRejectedDuringRotationRetriesOnceWithTheNewToken() = runBlocking {
        val items = open(this)
        pauseFirstImage = true
        val loading = async(Dispatchers.Default) { load(buildImageRequest(context, items[0])) }
        try {
            assertTrue(imageStarted.await(5, TimeUnit.SECONDS))
            token = "second"
            items.refreshSource()
        } finally {
            respond.countDown()
        }
        loading.await()
        assertEquals(listOf("Bearer first", "Bearer second"), requests)
        assertEquals(0, items.generation)
    }

    @Test fun diskCacheKeepsSuccessfulPhotosButRetriesUnavailablePreviewsAfterRotation() = runBlocking {
        val directory = Files.createTempDirectory("immich-previews").toFile()
        val disk = DiskCache.Builder().directory(directory.toPath().toOkioPath())
            .maxSizeBytes(4 * 1024 * 1024).build()
        val cached = loader.newBuilder().diskCache(disk).build()
        try {
            val items = open(this)
            suspend fun fetch(index: Int) = cached.execute(buildImageRequest(context, items[index])
                .newBuilder().memoryCachePolicy(CachePolicy.DISABLED).build())
            assertIs<SuccessResult>(fetch(0))
            missingPreview = true
            assertIs<ErrorResult>(fetch(1))
            missingPreview = false
            token = "second"
            items.refreshSource()
            assertEquals(DataSource.DISK, assertIs<SuccessResult>(fetch(0)).dataSource)
            assertEquals(DataSource.NETWORK, assertIs<SuccessResult>(fetch(1)).dataSource)
            assertEquals(listOf("Bearer first", "Bearer first", "Bearer second"), requests)
        } finally {
            cached.shutdown()
            disk.shutdown()
            directory.deleteRecursively()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun missingSinglePreviewRetriesOnlyOnSuccessfulAlbumRefresh() = runDesktopComposeUiTest {
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            assets = listOf("a")
            missingPreview = true
            val items = runBlocking { open(scope) }
            val media = MediaItemState(items[0])
            setContent {
                CompositionLocalProvider(LocalImageLoader provides loader) {
                    PagerItem(media, readMetadata = false)
                }
            }
            waitUntil(timeoutMillis = 5000) { media.error != null }
            missingPreview = false
            token = "second"
            failListing = true
            runBlocking { items.refreshSource() }
            mainClock.advanceTimeBy(500)
            waitForIdle()
            assertNotNull(media.error)
            assertEquals(listOf("Bearer first"), requests)
            failListing = false
            runBlocking { items.refreshSource() }
            waitUntil(timeoutMillis = 5000) { media.ready }
            assertEquals(listOf("Bearer first", "Bearer second"), requests)
            assertEquals(0, items.generation)
        } finally { scope.cancel() }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun onlyAnUnauthorizedVisibleImageNeedsToReloadAfterLogin() = runDesktopComposeUiTest {
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            val items = runBlocking { open(scope) }
            val media = MediaItemState(items[0])
            token = "second"
            setContent {
                CompositionLocalProvider(LocalImageLoader provides loader) {
                    PagerItem(media, readMetadata = false)
                }
            }
            waitUntil(timeoutMillis = 5000) { media.error != null }
            assertEquals(listOf("Bearer first"), requests)
            runBlocking { items.refreshSource() }
            waitUntil(timeoutMillis = 5000) { media.ready }
            val displayed = media.displayedImage
            token = "third"
            runBlocking { items.refreshSource() }
            mainClock.advanceTimeBy(500)
            waitForIdle()
            assertSame(displayed, media.displayedImage)
            assertEquals(0, items.generation)
            assertEquals(listOf("Bearer first", "Bearer second"), requests)
        } finally { scope.cancel() }
    }

    @Test fun tokenRotationKeepsPlaybackAndPreviouslyBuiltRequestsUseNewCredentials() = runTest {
        val items = open(backgroundScope)
        val page = items.loadedPages().getValue(0)
        val revision = items.pagesRevision
        val current = buildImageRequest(context, items[0])
        val next = buildMediaImageRequest(context, items[1])
        load(current)
        token = "second"
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(0, items.generation)
        assertEquals(revision, items.pagesRevision)
        assertSame(page, items.loadedPages().getValue(0))
        val rebuilt = buildImageRequest(context, items[0])
        assertEquals(current.memoryCacheKey, rebuilt.memoryCacheKey)
        assertEquals(current.diskCacheKey, rebuilt.diskCacheKey)
        load(next)
        load(rebuilt)
        assertEquals(listOf("Bearer first", "Bearer second", "Bearer second"), requests)
    }

    @Test fun optionalUserIdCanAppearOrDisappearButCannotChangeAccounts() = runTest {
        includeUserId = false
        val items = open(backgroundScope, ImmichSource("photos", url, 80,
            user = "alice@example.test", pass = "password", album = "photos"))
        val request = buildImageRequest(context, items[0])
        includeUserId = true
        token = "second"
        items.refreshSource()
        load(request)
        includeUserId = false
        token = "third"
        items.refreshSource()
        load(request)
        assertEquals(request.diskCacheKey, buildImageRequest(context, items[0]).diskCacheKey)
        includeUserId = true
        account = "two"
        token = "fourth"
        assets = listOf("c")
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(0, items.generation)
        assertEquals("Bearer third", buildImageRequest(context, items[0]).httpHeaders["Authorization"])
        assertEquals(listOf("Bearer second", "Bearer third"), requests)
    }

    @Test fun contentChangesReuseSurvivorsAndInvalidateReplacedImages() = runTest {
        val items = open(backgroundScope)
        val survivor = items[1]
        val before = buildImageRequest(context, survivor)
        token = "second"
        assets = listOf("b", "c")
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(1, items.generation)
        assertSame(survivor, items[0])
        load(before)
        load(buildImageRequest(context, items[1]))
        checksum = "v2"
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(2, items.generation)
        assertNotEquals(before.diskCacheKey, buildImageRequest(context, items[0]).diskCacheKey)
    }

    @Test fun failedAlbumReadKeepsTheQueueWithTheLatestSuccessfulLogin() = runTest {
        val items = open(backgroundScope)
        val next = buildImageRequest(context, items[1])
        token = "second"
        failListing = true
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(0, items.generation)
        assertEquals(2, items.size)
        load(next)
        assertEquals(listOf("Bearer second"), requests)
    }

    @Test fun separateAccountsAndApiKeysKeepIndependentRequestsAndCaches() = runTest {
        val first = open(backgroundScope)
        account = "two"
        token = "second"
        val second = open(backgroundScope)
        val a = buildImageRequest(context, first[0])
        val b = buildImageRequest(context, second[0])
        assertNotEquals(a.memoryCacheKey, b.memoryCacheKey)
        assertNotEquals(a.diskCacheKey, b.diskCacheKey)
        load(b)
        token = "first"
        load(a)
        val api = open(backgroundScope, ImmichSource("photos", url, 80,
            authType = IMMICH_AUTH_TYPE_API_KEY, apiKey = "api-key", album = "photos"))
        val request = buildImageRequest(context, api[0])
        assertNull(request.httpHeaders["Authorization"])
        assertEquals("api-key", request.httpHeaders["x-api-key"])
        load(request)
        assertEquals(listOf("Bearer second", "Bearer first", "api-key"), requests)
    }

    @Test fun apiKeyPlaybackDetectsAReplacedImageAtTheSameUrl() = runTest {
        val items = open(backgroundScope, ImmichSource("photos", url, 80,
            authType = IMMICH_AUTH_TYPE_API_KEY, apiKey = "api-key", album = "photos"))
        val before = buildImageRequest(context, items[0])
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(0, items.generation)
        checksum = "changed"
        items.refreshSource()
        testScheduler.runCurrent()
        assertEquals(1, items.generation)
        val after = buildImageRequest(context, items[0])
        assertNotEquals(before.diskCacheKey, after.diskCacheKey)
        assertEquals(setOf("x-api-key"), after.httpHeaders.asMap().keys)
        load(after)
    }

    private suspend fun open(scope: CoroutineScope, source: ImmichSource = ImmichSource(
        "photos", url, 80, user = account, pass = "password", album = "photos"
    )): PagingPlayItems {
        val state = model.getPagedImageFileInfo(source, coroutineScope = scope)
        return assertIs<UiState.Content<PagingPlayItems>>(state).data
    }

    private suspend fun load(request: ImageRequest) = withContext(Dispatchers.Default) {
        val uncached = request.newBuilder().memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED).build()
        assertIs<SuccessResult>(loader.execute(uncached))
    }

    private fun album(ids: List<String>) = """
        {"albumName":"photos","description":"","createdAt":"","updatedAt":"","id":"photos","ownerId":"one",
        "owner":{"id":"one","email":"","name":"","profileImagePath":"","avatarColor":"","profileChangedAt":""},
        "shared":false,"hasSharedLink":false,"assetCount":${ids.size},"isActivityEnabled":false,"order":"asc",
        "assets":[${ids.joinToString { id -> asset(id) }}]}
    """

    private fun asset(id: String) = """
        {"id":"$id","deviceAssetId":"","ownerId":"one","deviceId":"","type":"IMAGE","originalPath":"",
        "originalFileName":"$id.png","originalMimeType":"image/png","thumbhash":"","fileCreatedAt":"",
        "fileModifiedAt":"","localDateTime":"","updatedAt":"","isFavorite":false,"isArchived":false,
        "isTrashed":false,"duration":"","checksum":"$checksum","isOffline":false,"hasMetadata":false,"resized":true}
    """
}
